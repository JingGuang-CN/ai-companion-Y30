//! Y30 热加载模块（G-… 补全）：插件与提示词的「在线热更新」。
//!
//! 现状：宿主底层已具备 `PluginRegistry::rescan()`（重扫插件目录）与
//! `AssemblyEngine::assemble()`（全量重装配，且装配起首即 `PromptStore::load`，
//! 会从磁盘重新读 `prompts.json`）。因此「重新扫描 + 全量重装配」即可同时完成
//! **插件贡献提示词** 与 **用户自有提示词** 的热更新。
//!
//! 本模块提供两个职责：
//! 1. [`reload_from_arcs`]：轻量统一入口，用 `Arc<Mutex<…>>` 参数驱动一次热重载，
//!    既被 RPC 端点（`core.hot.reload`）调用，也被后台轮询线程复用。
//! 2. [`dir_fingerprint`]：对插件目录树 + `prompts.json` 求一个廉价指纹，后台线程
//!    每轮对比，变化即触发重载。全程 **零新依赖**（不引 notify/tokio），用轮询实现，
//!    因此打包成 exe 后照常可用。
//!
//! 膜原则：热重载只重装配「插件贡献 + 用户状态」，宿主底层只读，卸载/回退不改宿主本体。

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use crate::log::LogManager;
use crate::plugin_runtime::AssemblyEngine;
use crate::plugins::PluginRegistry;

/// 执行一次热重载：重扫插件目录 + 全量重装配（含重新 load prompts.json）。
/// 返回装配成功的插件数（失败侧不计入）。
/// 任一步骤加锁失败则安全返回 0，不 panic、不重复进入装配。
pub fn reload_from_arcs(
    plugins: &Arc<Mutex<PluginRegistry>>,
    assembly: &Arc<Mutex<AssemblyEngine>>,
    log_mgr: &Arc<Mutex<LogManager>>,
    area: &str,
) -> usize {
    // 1) 重扫插件目录（插件的新增/删除/修改在此可见）。
    let descriptors = match plugins.lock() {
        Ok(mut p) => {
            p.rescan();
            p.list_descriptors()
        }
        Err(_) => return 0,
    };

    // 2) 全量重装配；assemble 起首 `PromptsStore.load` 会把磁盘 prompt 重新读进内存。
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

/// 计算插件区域的热载指纹：插件目录树下每个文件 (相对路径, 字节长, mtime)
/// 加上 `prompts.json` 的 mtime，拼接成一个字符串。任何相关文件新增/删除/改写
/// 都会改变指纹，从而被后台线程识别并触发重载。
pub fn dir_fingerprint(area: &str) -> String {
    let mut parts: Vec<String> = Vec::new();
    collect_tree(&Path::new(area).join("plugins"), &mut parts);
    // prompts.json 的 mtime（用户提示词持久化文件）。
    let prompts = Path::new(area).join("prompts.json");
    parts.push(format!(
        "prompts.json:{}",
        file_mtime(&prompts).unwrap_or(0)
    ));
    parts.join("|")
}

/// 递归收集 `dir` 下所有文件的指纹片段「路径:len:mtime」。
/// 采用完整路径即可——指纹只需「任意文件新增/删除/改写 → 改变」，无需规范化相对路径。
///
/// 排除两类路径（ 否则会造成启动期指纹抖动 → 连续热重载 → 应用卡死）：
/// - `__pycache__`：sidecar 每次冷启动都会写 .pyc，mtime 必变 → 指纹必变 →
///   重载 → 重启 sidecar → 再写 pyc → 死循环（实测启动期连续 4 波重装配）；
/// - `model/` 等大体积静态资产：纯只读资源（如 90MB 向量模型），永不参与
///   热更新判定，却让每轮指纹扫描白做大量 stat。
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
            // 运行期数据文件：随对话不断改写，与「部署语义变化」无关，
            // 进指纹会让每次聊天都触发无谓 rescan（实测）。
            const DATA_FILES: &[&str] = &[
                "conversations.json", "memories.json", "_diary.json",
                "state.json", "agent_audit.json", "character.json",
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