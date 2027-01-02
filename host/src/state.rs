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
        let mut s = Self {
            snapshots: BTreeMap::new(),
            area: area.to_string(),
            next_id: 1,
        };
        s.reload();
        s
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
        let snap = Snapshot {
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
        self.snapshots.insert(id, snap.clone());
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
        let dir = &self.area;
        if dir.is_empty() {
            return Ok(());
        }
        std::fs::create_dir_all(dir).map_err(|e| format!("创建目录失败: {e}"))?;
        let tmp = format!("{}/.snapshots.ndjson.tmp", dir);
        let final_ = self.file_path();
        let mut buf = String::new();
        for snap in self.snapshots.values() {
            buf.push_str(&serialize_snapshot(snap));
            buf.push('\n');
        }
        std::fs::write(&tmp, buf.as_bytes()).map_err(|e| format!("写临时快照文件失败: {e}"))?;
        std::fs::rename(&tmp, &final_).map_err(|e| format!("快照文件原子替换失败: {e}"))
    }

    fn reload(&mut self) {
        if self.area.is_empty() {
            return;
        }
        let path = self.file_path();
        let data = match std::fs::read_to_string(&path) {
            Ok(d) => d,
            Err(_) => return,
        };
        let mut max_id = 0u64;
        for line in data.lines() {
            if let Some(s) = deserialize_snapshot(line) {
                if s.snapshot_id >= max_id {
                    max_id = s.snapshot_id + 1;
                }
                self.snapshots.insert(s.snapshot_id, s);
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
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn serialize_snapshot(s: &Snapshot) -> String {
    let mut out = String::new();
    out.push('{');
    let mut first = true;
    let mut field = |key: &str, val: &str, out: &mut String| {
        if !first {
            out.push(',');
        }
        first = false;
        let _ = write!(out, "\"{}\":{}", key, quote(val));
    };
    field("snapshot_id", &s.snapshot_id.to_string(), &mut out);
    field("name", &s.name, &mut out);
    field("kind", &s.kind, &mut out);
    field("content", &s.content, &mut out);
    field(
        "tags",
        &format!(
            "[{}]",
            s.tags
                .iter()
                .map(|t| quote(t))
                .collect::<Vec<_>>()
                .join(",")
        ),
        &mut out,
    );
    field(
        "enabled",
        if s.enabled { "true" } else { "false" },
        &mut out,
    );
    field(
        "readonly",
        if s.readonly { "true" } else { "false" },
        &mut out,
    );
    field("created_at", &s.created_at.to_string(), &mut out);
    out.push('}');
    out
}

fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn deserialize_snapshot(line: &str) -> Option<Snapshot> {
    let v = crate::json::parse(line).ok()?;
    let field = |k: &str| -> Option<String> {
        let val = v.get(k)?;
        match val {
            crate::json::Value::Str(s) => Some(s.clone()),
            crate::json::Value::Num(n) => Some(format!("{}", *n as u64)),
            crate::json::Value::Bool(b) => Some(b.to_string()),
            crate::json::Value::Arr(items) => Some(
                items
                    .iter()
                    .filter_map(|i| i.as_str().map(|s| s.to_string()))
                    .collect::<Vec<_>>()
                    .join(","),
            ),
            _ => None,
        }
    };
    let snapshot_id = v.get("snapshot_id")?.as_u64()?;
    Some(Snapshot {
        snapshot_id,
        name: field("name").unwrap_or_default(),
        kind: field("kind").unwrap_or_default(),
        content: field("content").unwrap_or_default(),
        tags: match v.get("tags") {
            Some(crate::json::Value::Arr(items)) => items
                .iter()
                .filter_map(|i| i.as_str().map(|s| s.to_string()))
                .collect(),
            _ => vec![],
        },
        enabled: v
            .get("enabled")
            .as_ref()
            .and_then(|x| x.as_bool())
            .unwrap_or(true),
        readonly: v
            .get("readonly")
            .as_ref()
            .and_then(|x| x.as_bool())
            .unwrap_or(false),
        created_at: v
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
        let a = tmp_area("a");
        let mut s = Store::new(&a);
        let id1 = s
            .save("甲", "note", "hello", vec!["x".into(), "y".into()])
            .unwrap();
        let id2 = s.save("乙", "note", "world", vec![]).unwrap();
        assert_eq!(s.len(), 2, "两份快照可区分");
        assert_ne!(id1, id2, "快照身份分离");
        assert_eq!(
            s.get_by_id(id1).unwrap().content,
            "hello",
            "按 id 恢复(content)"
        );
        assert_eq!(
            s.get_by_id(id2).unwrap().content,
            "world",
            "按 id 恢复(另一条)"
        );
        let g = s.get_by_id(id1).unwrap();
        assert_eq!(g.name, "甲");
        assert_eq!(g.kind, "note");
        assert_eq!(g.tags, vec!["x", "y"]);
        assert!(g.enabled && !g.readonly);
        assert!(g.created_at > 0);
        assert!(s.delete(id1));
        assert!(!s.delete(id1), "重复删除 false");
        assert_eq!(s.len(), 1);
        clear_area(&a);
    }

    #[test]
    fn restart_reload_readable() {
        let a = tmp_area("reload");
        {
            let mut s = Store::new(&a);
            s.save("A", "note", "one", vec![]).unwrap();
            s.save("B", "note", "two", vec![]).unwrap();
        }
        let s2 = Store::new(&a);
        assert_eq!(s2.len(), 2, "重启可读");
        assert_eq!(s2.list()[1].content, "two", "内容完整恢复");
        assert_eq!(s2.list()[1].snapshot_id, 2, "id 递增恢复");
        clear_area(&a);
    }

    #[test]
    fn corrupt_line_skipped_session_survives() {
        let a = tmp_area("corrupt");
        let _ = std::fs::create_dir_all(&a);
        let path = format!("{a}/snapshots.ndjson");
        std::fs::write(&path, format!(
            "{{\"snapshot_id\":1,\"name\":\"ok\",\"kind\":\"n\",\"content\":\"c\",\"tags\":[],\"enabled\":true,\"readonly\":false,\"created_at\":1}}\n{{not json}}\n"
        )).unwrap();
        let s = Store::new(&a);
        assert_eq!(s.len(), 1, "坏行跳过，会话存活");
        assert_eq!(s.list()[0].content, "c");
        clear_area(&a);
    }

    #[test]
    fn snapshot_id_independent_from_entries() {
        let a = tmp_area("ids");
        let mut s = Store::new(&a);
        let one = s.save("e", "note", "1", vec![]).unwrap();
        let two = s.save("e", "note", "2", vec![]).unwrap();
        assert!(one != two);
        assert_eq!(s.get_by_id(one).unwrap().content, "1");
        assert_eq!(s.get_by_id(two).unwrap().content, "2");
        clear_area(&a);
    }
}
