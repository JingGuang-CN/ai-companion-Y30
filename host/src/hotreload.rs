use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::{Arc, Mutex};

use crate::log::LogManager;
use crate::plugin_runtime::AssemblyEngine;
use crate::plugins::PluginRegistry;

pub fn reload_plugins(
    plugins: &Arc<Mutex<PluginRegistry>>,
    assembly: &Rc<Mutex<AssemblyEngine>>,
    log_mgr: &Arc<Mutex<LogManager>>,
    area: &str,
) -> usize {
    let descriptors = match plugins.lock() {
        Ok(mut p) => {
            p.rescan();
            p.list_descriptors()
        }
        Err(_) => return 0,
    };

    let data_dir = Path::new(area);
    let mut assembly_guard = match assembly.lock() {
        Ok(a) => a,
        Err(_) => return 0,
    };
    let result = match log_mgr.lock() {
        Ok(guard) => assembly_guard.assemble(&descriptors, data_dir, &*guard),
        Err(_) => return 0,
    };
    result.spawned.len()
}

pub fn dir_fingerprint(area: &str) -> String {
    let mut fingerprint_parts: Vec<String> = Vec::new();
    collect_tree(&Path::new(area).join("plugins"), &mut fingerprint_parts);
    let prompts_path = Path::new(area).join("prompts.json");
    fingerprint_parts.push(format!(
        "prompts.json:{}",
        file_mtime(&prompts_path).unwrap_or(0)
    ));
    fingerprint_parts.join("|")
}

fn collect_tree(dir: &Path, parts: &mut Vec<String>) {
    if !dir.is_dir() {
        return;
    }
    if let Some(name) = dir.file_name().and_then(|name| name.to_str()) {
        if name == "__pycache__" || name == "model" {
            return;
        }
    }
    let mut tree_entries: Vec<PathBuf> = match std::fs::read_dir(dir) {
        Ok(rd) => rd
            .filter_map(|entry| entry.ok().map(|entry| entry.path()))
            .collect(),
        Err(_) => return,
    };
    tree_entries.sort();
    for path in tree_entries {
        let metadata = match std::fs::metadata(&path) {
            Ok(m) => m,
            Err(_) => continue,
        };
        if metadata.is_dir() {
            collect_tree(&path, parts);
        } else if metadata.is_file() {
            let name = path
                .file_name()
                .and_then(|name| name.to_str())
                .unwrap_or("");
            const DATA_FILES: &[&str] = &[
                "conversations.json",
                "memories.json",
                "_diary.json",
                "state.json",
                "agent_audit.json",
                "character.json",
            ];
            if DATA_FILES.contains(&name) {
                continue;
            }
            let ext_ok = path
                .extension()
                .and_then(|entry| entry.to_str())
                .map(|entry| !matches!(entry, "pyc" | "pyo" | "log"))
                .unwrap_or(true);
            if !ext_ok {
                continue;
            }
            parts.push(format!(
                "{}:{}:{}",
                path.display(),
                metadata.len(),
                mtime(&metadata)
            ));
        }
    }
}

fn file_mtime(path: &Path) -> Option<u64> {
    let metadata = std::fs::metadata(path).ok()?;
    Some(mtime(&metadata))
}

fn mtime(metadata: &std::fs::Metadata) -> u64 {
    metadata
        .modified()
        .ok()
        .and_then(|modified| modified.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|duration| duration.as_secs())
        .unwrap_or(0)
}
