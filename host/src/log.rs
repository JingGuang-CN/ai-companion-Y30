//! 日志管理模块（G-19 补缺）：运行时日志记录与查询。
//!
//! 日志目录：<area>/logs/
//! 日志文件：<area>/logs/app.ndjson（按行追加）
//!
//! 协议接口：
//! - core.log.list → 列出日志条目（支持分页、过滤）
//! - core.log.export → 导出日志为文本
//! - core.log.clear → 清空日志

use std::fs;
use std::io::Write as _;
use std::path::PathBuf;

use crate::json::{parse, to_string, Value};

/// 一条日志条目。
#[derive(Debug, Clone)]
pub struct LogEntry {
    pub timestamp: u64,
    pub level: String,
    pub source: String,
    pub message: String,
}

impl LogEntry {
    /// 序列化为 NDJSON。
    pub fn to_ndjson(&self) -> String {
        let v = Value::Obj(vec![
            ("timestamp".into(), Value::Num(self.timestamp as f64)),
            ("level".into(), Value::Str(self.level.clone())),
            ("source".into(), Value::Str(self.source.clone())),
            ("message".into(), Value::Str(self.message.clone())),
        ]);
        to_string(&v)
    }

    /// 从 NDJSON 解析。
    pub fn from_ndjson(line: &str) -> Option<Self> {
        let v = parse(line).ok()?;
        let get_str = |k: &str| -> Option<String> {
            v.get(k).and_then(|x| x.as_str()).map(|s| s.to_string())
        };
        let timestamp = v.get("timestamp").and_then(|x| x.as_u64())?;
        Some(LogEntry {
            timestamp,
            level: get_str("level")?,
            source: get_str("source")?,
            message: get_str("message")?,
        })
    }
}

/// 日志管理器。
#[derive(Debug)]
pub struct LogManager {
    log_path: PathBuf,
}

impl LogManager {
    /// 初始化。
    pub fn new(area: &str) -> Self {
        let log_path = if area.is_empty() {
            // 内存态：使用临时文件。
            let tmp = std::env::temp_dir().join("y30_app.log");
            tmp
        } else {
            let p = PathBuf::from(area).join("logs");
            let _ = fs::create_dir_all(&p);
            p.join("app.ndjson")
        };
        // 确保文件存在。
        if !log_path.exists() {
            let _ = fs::write(&log_path, "");
        }
        Self {
            log_path,
        }
    }

    /// 追加一条日志。
    pub fn append(&self, level: &str, source: &str, message: &str) {
        let entry = LogEntry {
            timestamp: now_u64(),
            level: level.to_string(),
            source: source.to_string(),
            message: message.to_string(),
        };
        if let Err(e) = fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.log_path)
            .and_then(|mut f| writeln!(f, "{}", entry.to_ndjson()))
        {
            eprintln!("[log] 写入失败: {}: {}", self.log_path.display(), e);
        }
    }

    /// 列出日志条目（支持分页）。
    pub fn list(&self, limit: usize, offset: usize, level: Option<&str>, source: Option<&str>) -> Vec<Value> {
        let Ok(content) = fs::read_to_string(&self.log_path) else {
            return vec![];
        };
        let mut entries: Vec<LogEntry> = content
            .lines()
            .filter_map(|l| LogEntry::from_ndjson(l.trim()))
            .collect();
        // 按时间倒序。
        entries.sort_by(|a, b| b.timestamp.cmp(&a.timestamp));
        // 过滤。
        if let Some(lvl) = level {
            entries.retain(|e| e.level == lvl);
        }
        if let Some(src) = source {
            entries.retain(|e| e.source == src);
        }
        // 分页。
        entries
            .into_iter()
            .skip(offset)
            .take(limit)
            .map(|e| {
                Value::Obj(vec![
                    ("timestamp".into(), Value::Num(e.timestamp as f64)),
                    ("level".into(), Value::Str(e.level)),
                    ("source".into(), Value::Str(e.source)),
                    ("message".into(), Value::Str(e.message)),
                ])
            })
            .collect()
    }

    /// 导出日志为文本。
    pub fn export(&self, limit: usize) -> Result<String, String> {
        let Ok(content) = fs::read_to_string(&self.log_path) else {
            return Ok(String::new());
        };
        let mut entries: Vec<LogEntry> = content
            .lines()
            .filter_map(|l| LogEntry::from_ndjson(l.trim()))
            .collect();
        entries.sort_by(|a, b| a.timestamp.cmp(&b.timestamp));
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

    /// 清空日志。
    pub fn clear(&self) -> Result<String, String> {
        fs::write(&self.log_path, "").map_err(|e| format!("清空日志失败: {e}"))?;
        Ok("ok".to_string())
    }

    /// 获取日志文件路径。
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
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn append_and_list() {
        let area = std::env::temp_dir()
            .join("y30_log_test")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let mgr = LogManager::new(&area);
            mgr.append("INFO", "test", "message 1");
            mgr.append("WARN", "test", "message 2");
            mgr.append("ERROR", "test", "message 3");

            let entries = mgr.list(10, 0, None, None);
            assert_eq!(entries.len(), 3, "应有 3 条日志");

            // 过滤级别。
            let infos = mgr.list(10, 0, Some("INFO"), None);
            assert_eq!(infos.len(), 1, "只有 1 条 INFO");
        }
        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn clear_removes_all() {
        let area = std::env::temp_dir()
            .join("y30_log_clear")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let mgr = LogManager::new(&area);
            mgr.append("INFO", "test", "msg");
            assert!(mgr.clear().is_ok());
            let entries = mgr.list(10, 0, None, None);
            assert_eq!(entries.len(), 0, "清空后应为空");
        }
        let _ = fs::remove_dir_all(&area);
    }
}
