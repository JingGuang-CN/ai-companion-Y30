use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use crate::log::LogManager;
use crate::plugin_runtime::AssemblyEngine;
use crate::plugins::PluginRegistry;

pub fn reload_from_arcs(
    plugins: &Arc<Mutex<PluginRegistry>>,
    assembly: &Arc<Mutex<AssemblyEngine>>,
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
    let mut asm = match assembly.lock() {
        Ok(a) => a,
        Err(_) => return 0,
    };
    let result = match log_mgr.lock() {
        Ok(guard) => asm.assemble(&descriptors, data_dir, &*guard),
        Err(_) => return 0,
    };
    result.spawned.len()
}

pub fn dir_fingerprint(area: &str) -> String {
    let mut parts: Vec<String> = Vec::new();
    collect_tree(&Path::new(area).join("plugins"), &mut parts);
    let prompts = Path::new(area).join("prompts.json");
    parts.push(format!(
        "prompts.json:{}",
        file_mtime(&prompts).unwrap_or(0)
    ));
    parts.join("|")
}

fn collect_tree(dir: &Path, out: &mut Vec<String>) {
    if !dir.is_dir() {
        return;
    }
    if let Some(name) = dir.file_name().and_then(|n| n.to_str()) {
        if name == "__pycache__" || name == "model" {
            return;
        }
    }
    let mut entries: Vec<PathBuf> = match std::fs::read_dir(dir) {
        Ok(rd) => rd.filter_map(|e| e.ok().map(|e| e.path())).collect(),
        Err(_) => return,
    };
    entries.sort();
    for p in entries {
        let md = match std::fs::metadata(&p) {
            Ok(m) => m,
            Err(_) => continue,
        };
        if md.is_dir() {
            collect_tree(&p, out);
        } else if md.is_file() {
            let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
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
            let ext_ok = p
                .extension()
                .and_then(|e| e.to_str())
                .map(|e| !matches!(e, "pyc" | "pyo" | "log"))
                .unwrap_or(true);
            if !ext_ok {
                continue;
            }
            out.push(format!("{}:{}:{}", p.display(), md.len(), mtime(&md)));
        }
    }
}

fn file_mtime(p: &Path) -> Option<u64> {
    let md = std::fs::metadata(p).ok()?;
    Some(mtime(&md))
}

fn mtime(md: &std::fs::Metadata) -> u64 {
    md.modified()
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_secs())
        .unwrap_or(0)
}
