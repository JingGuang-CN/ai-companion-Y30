use std::collections::BTreeMap;
use std::fmt::Write as _;

#[derive(Debug, Clone, PartialEq)]
pub struct Snapshot {
    pub snapshot_id: u64,
    pub name: String,
    pub kind: String,
    pub content: String,
    pub tags: Vec<String>,
    pub enabled: bool,
    pub readonly: bool,
    pub created_at: u64,
}

#[derive(Debug)]
pub struct Store {
    snapshots: BTreeMap<u64, Snapshot>,
    area: String,
    next_id: u64,
}

impl Store {
    pub fn new(area: &str) -> Self {
        let mut store = Self {
            snapshots: BTreeMap::new(),
            area: area.to_string(),
            next_id: 1,
        };
        store.reload();
        store
    }

    pub fn file_path(&self) -> String {
        format!("{}/snapshots.ndjson", self.area)
    }

    pub fn area(&self) -> &str {
        &self.area
    }

    pub fn save(
        &mut self,
        name: &str,
        kind: &str,
        content: &str,
        tags: Vec<String>,
    ) -> Result<u64, String> {
        let id = self.next_id;
        self.next_id += 1;
        let snapshot = Snapshot {
            snapshot_id: id,
            name: name.to_string(),
            kind: kind.to_string(),
            content: content.to_string(),
            tags,
            enabled: true,
            readonly: false,
            created_at: now_u64(),
        };
        let before = self.snapshots.len();
        self.snapshots.insert(id, snapshot.clone());
        if let Err(e) = self.persist_atomic() {
            self.snapshots.remove(&id);
            if self.snapshots.len() == before {
                self.next_id -= 1;
            }
            return Err(e);
        }
        Ok(id)
    }

    pub fn get_by_id(&self, id: u64) -> Option<&Snapshot> {
        self.snapshots.get(&id)
    }

    pub fn list(&self) -> Vec<Snapshot> {
        self.snapshots.values().cloned().collect()
    }

    pub fn delete(&mut self, id: u64) -> bool {
        let existed = self.snapshots.remove(&id).is_some();
        if existed {
            let _ = self.persist_atomic();
        }
        existed
    }

    pub fn len(&self) -> usize {
        self.snapshots.len()
    }

    pub fn is_empty(&self) -> bool {
        self.snapshots.is_empty()
    }

    fn persist_atomic(&self) -> Result<(), String> {
        let area = &self.area;
        if area.is_empty() {
            return Ok(());
        }
        std::fs::create_dir_all(area).map_err(|e| format!("创建目录失败: {e}"))?;
        let temp_path = format!("{}/.snapshots.ndjson.tmp", area);
        let final_path = self.file_path();
        let mut buffer = String::new();
        for snapshot in self.snapshots.values() {
            buffer.push_str(&serialize_snapshot(snapshot));
            buffer.push('\n');
        }
        std::fs::write(&temp_path, buffer.as_bytes())
            .map_err(|e| format!("写临时快照文件失败: {e}"))?;
        std::fs::rename(&temp_path, &final_path).map_err(|e| format!("快照文件原子替换失败: {e}"))
    }

    fn reload(&mut self) {
        if self.area.is_empty() {
            return;
        }
        let path = self.file_path();
        let data = match std::fs::read_to_string(&path) {
            Ok(data) => data,
            Err(_) => return,
        };
        let mut max_id = 0u64;
        for line in data.lines() {
            if let Some(snapshot) = deserialize_snapshot(line) {
                if snapshot.snapshot_id >= max_id {
                    max_id = snapshot.snapshot_id + 1;
                }
                self.snapshots.insert(snapshot.snapshot_id, snapshot);
            }
        }
        if max_id > self.next_id {
            self.next_id = max_id;
        }
    }
}

impl Default for Store {
    fn default() -> Self {
        Self::new("")
    }
}

pub fn now_u64() -> u64 {
    use std::time::{SystemTime, UNIX_EPOCH};
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_secs())
        .unwrap_or(0)
}

fn serialize_snapshot(snapshot: &Snapshot) -> String {
    let mut output = String::new();
    output.push('{');
    let mut first = true;
    let mut field = |key: &str, value: &str, output: &mut String| {
        if !first {
            output.push(',');
        }
        first = false;
        let _ = write!(output, "\"{}\":{}", key, quote(value));
    };
    field(
        "snapshot_id",
        &snapshot.snapshot_id.to_string(),
        &mut output,
    );
    field("name", &snapshot.name, &mut output);
    field("kind", &snapshot.kind, &mut output);
    field("content", &snapshot.content, &mut output);
    field(
        "tags",
        &format!(
            "[{}]",
            snapshot
                .tags
                .iter()
                .map(|tag| quote(tag))
                .collect::<Vec<_>>()
                .join(",")
        ),
        &mut output,
    );
    field(
        "enabled",
        if snapshot.enabled { "true" } else { "false" },
        &mut output,
    );
    field(
        "readonly",
        if snapshot.readonly { "true" } else { "false" },
        &mut output,
    );
    field("created_at", &snapshot.created_at.to_string(), &mut output);
    output.push('}');
    output
}

fn quote(text: &str) -> String {
    let mut output = String::with_capacity(text.len() + 2);
    output.push('"');
    for ch in text.chars() {
        match ch {
            '"' => output.push_str("\\\""),
            '\\' => output.push_str("\\\\"),
            '\n' => output.push_str("\\n"),
            ch => output.push(ch),
        }
    }
    output.push('"');
    output
}

fn deserialize_snapshot(line: &str) -> Option<Snapshot> {
    let value = crate::json::parse(line).ok()?;
    let field = |key: &str| -> Option<String> {
        let field_value = value.get(key)?;
        match field_value {
            crate::json::Value::Str(s) => Some(s.clone()),
            crate::json::Value::Num(number) => Some(format!("{}", *number as u64)),
            crate::json::Value::Bool(b) => Some(b.to_string()),
            crate::json::Value::Arr(items) => Some(
                items
                    .iter()
                    .filter_map(|item| item.as_str().map(|s| s.to_string()))
                    .collect::<Vec<_>>()
                    .join(","),
            ),
            _ => None,
        }
    };
    let snapshot_id = value.get("snapshot_id")?.as_u64()?;
    Some(Snapshot {
        snapshot_id,
        name: field("name").unwrap_or_default(),
        kind: field("kind").unwrap_or_default(),
        content: field("content").unwrap_or_default(),
        tags: match value.get("tags") {
            Some(crate::json::Value::Arr(items)) => items
                .iter()
                .filter_map(|item| item.as_str().map(|s| s.to_string()))
                .collect(),
            _ => vec![],
        },
        enabled: value
            .get("enabled")
            .as_ref()
            .and_then(|x| x.as_bool())
            .unwrap_or(true),
        readonly: value
            .get("readonly")
            .as_ref()
            .and_then(|x| x.as_bool())
            .unwrap_or(false),
        created_at: value
            .get("created_at")
            .as_ref()
            .and_then(|x| x.as_u64())
            .unwrap_or(0),
    })
}

#[cfg(test)]
fn clear_area(area: &str) {
    let _ = std::fs::remove_file(format!("{area}/snapshots.ndjson"));
    let _ = std::fs::remove_file(format!("{area}/.snapshots.ndjson.tmp"));
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp_area(tag: &str) -> String {
        let dir = std::env::temp_dir()
            .join(format!("yoruprism_store_test_{tag}_{}", now_u64()))
            .to_string_lossy()
            .into_owned();
        let _ = std::fs::create_dir_all(&dir);
        dir
    }

    #[test]
    fn save_get_list_delete_roundtrip() {
        let area = tmp_area("a");
        let mut store = Store::new(&area);
        let id1 = store
            .save("甲", "note", "hello", vec!["x".into(), "y".into()])
            .unwrap();
        let id2 = store.save("乙", "note", "world", vec![]).unwrap();
        assert_eq!(store.len(), 2, "两份快照可区分");
        assert_ne!(id1, id2, "快照身份分离");
        assert_eq!(
            store.get_by_id(id1).unwrap().content,
            "hello",
            "按 id 恢复(content)"
        );
        assert_eq!(
            store.get_by_id(id2).unwrap().content,
            "world",
            "按 id 恢复(另一条)"
        );
        let got = store.get_by_id(id1).unwrap();
        assert_eq!(got.name, "甲");
        assert_eq!(got.kind, "note");
        assert_eq!(got.tags, vec!["x", "y"]);
        assert!(got.enabled && !got.readonly);
        assert!(got.created_at > 0);
        assert!(store.delete(id1));
        assert!(!store.delete(id1), "重复删除 false");
        assert_eq!(store.len(), 1);
        clear_area(&area);
    }

    #[test]
    fn restart_reload_readable() {
        let area = tmp_area("reload");
        {
            let mut store = Store::new(&area);
            store.save("A", "note", "one", vec![]).unwrap();
            store.save("B", "note", "two", vec![]).unwrap();
        }
        let restarted = Store::new(&area);
        assert_eq!(restarted.len(), 2, "重启可读");
        assert_eq!(restarted.list()[1].content, "two", "内容完整恢复");
        assert_eq!(restarted.list()[1].snapshot_id, 2, "id 递增恢复");
        clear_area(&area);
    }

    #[test]
    fn corrupt_line_skipped_session_survives() {
        let area = tmp_area("corrupt");
        let _ = std::fs::create_dir_all(&area);
        let path = format!("{area}/snapshots.ndjson");
        std::fs::write(&path, "{\"snapshot_id\":1,\"name\":\"ok\",\"kind\":\"n\",\"content\":\"c\",\"tags\":[],\"enabled\":true,\"readonly\":false,\"created_at\":1}\n{not json}\n").unwrap();
        let store = Store::new(&area);
        assert_eq!(store.len(), 1, "坏行跳过，会话存活");
        assert_eq!(store.list()[0].content, "c");
        clear_area(&area);
    }

    #[test]
    fn snapshot_id_independent_from_entries() {
        let area = tmp_area("ids");
        let mut store = Store::new(&area);
        let one = store.save("e", "note", "1", vec![]).unwrap();
        let two = store.save("e", "note", "2", vec![]).unwrap();
        assert!(one != two);
        assert_eq!(store.get_by_id(one).unwrap().content, "1");
        assert_eq!(store.get_by_id(two).unwrap().content, "2");
        clear_area(&area);
    }
}
