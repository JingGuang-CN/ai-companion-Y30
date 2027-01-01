//! 依赖协调器（DependencyCoordinator）。
//!
//! 静态拓扑排序只决定一次**启动顺序**；成熟插件系统还需要处理能力的**动态出现与消失**：
//!
//! ```text
//! 消费者先启动 -> WaitingDependencies
//! 提供者出现   -> Active
//! 提供者停止   -> WaitingDependencies（或 Paused）
//! 提供者恢复   -> 重新 Active
//! ```
//!
//! 阶段 0 提供两块能力：
//! - [`DependencyCoordinator::topo_order`]：按 `requires` 做静态拓扑排序（循环检测）。
//! - [`DependencyCoordinator::readiness`]：给定**当前已提供的能力集**，算出每个
//!   插件还缺哪些依赖（缺失为空 == 就绪 == Active；非空 == WaitingDependencies）。
//!   二者都基于 `provides/requires` 的**能力索引**，与内部代际号/激活号无关，可跨宿主复验。

use std::collections::{HashMap, HashSet, VecDeque};

/// 一个能力（如 `core.store`、`echo.echo`）。由非全角：`"{插件id}.{能力名}"`。
#[derive(Debug, Clone, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Capability(pub String);

/// 插件的静态声明（供协调器使用）。
#[derive(Debug, Clone, Default)]
pub struct PluginSpec {
    pub id: String,
    /// 提供的能力（进能力索引，不产生 RegistrationHandle）。
    pub provides: Vec<Capability>,
    /// 硬依赖的能力（全就绪才 Active；缺失 -> WaitingDependencies）。
    pub requires: Vec<Capability>,
    /// 可选依赖的能力（G-11 补缺）：缺失**不阻塞**就绪/Active；
    /// 若被提供则参与拓扑排序（提供者仍须先于消费者启动）。
    pub optional: Vec<Capability>,
    /// 排序依赖（G-11 补缺）：指定的插件 id 必须先于本插件启动（仅影响 topo，不影响 readiness）。
    pub after: Vec<String>,
}

/// 每个插件的就绪判定。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Readiness {
    pub plugin_id: String,
    /// 还缺的能力；为空 == 就绪（可 Active）。
    pub missing: Vec<Capability>,
}

impl Readiness {
    pub fn is_ready(&self) -> bool {
        self.missing.is_empty()
    }
}

/// 依赖协调错误。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ResolveError {
    /// 依赖成环：列出环上的插件 id 顺序。
    Cycle(Vec<String>),
}

/// 依赖协调器。
#[derive(Debug, Clone, Default)]
pub struct DependencyCoordinator {
    specs: HashMap<String, PluginSpec>,
}

impl DependencyCoordinator {
    pub fn new(specs: Vec<PluginSpec>) -> Self {
        let map = specs.into_iter().map(|s| (s.id.clone(), s)).collect();
        Self { specs: map }
    }

    /// 静态拓扑排序：按 `requires` 决定启动顺序。
    /// 提供者必须先于消费者启动。有环返回 `ResolveError::Cycle`，不 panic。
    pub fn topo_order(&self) -> Result<Vec<String>, ResolveError> {
        // 反查能力 -> 提供者（一个能力可被多提供者提供；先到先得即可）。
        let mut owned_by: HashMap<Capability, String> = HashMap::new();
        let mut specs: Vec<(&String, &PluginSpec)> = self.specs.iter().collect();
        specs.sort_by(|(left, _), (right, _)| left.cmp(right));
        for (id, spec) in specs {
            for c in &spec.provides {
                owned_by.entry(c.clone()).or_insert_with(|| id.clone());
            }
        }

        // 建依赖图：边 p -> id 表示"p 必须先于 id 启动"（id 依赖 p 提供的能力）。
        let mut graph: HashMap<String, HashSet<String>> = HashMap::new();
        for (id, _) in &self.specs {
            graph.entry(id.clone()).or_default();
        }
        for (id, spec) in &self.specs {
            // 硬依赖（requires）。
            for need in &spec.requires {
                if let Some(provider) = owned_by.get(need) {
                    if provider != id {
                        graph.get_mut(provider).unwrap().insert(id.clone());
                    }
                }
            }
            // 可选依赖（optional）：仅当能力确实被提供时才产生排序约束，缺失不建边。
            for want in &spec.optional {
                if let Some(provider) = owned_by.get(want) {
                    if provider != id {
                        graph.get_mut(provider).unwrap().insert(id.clone());
                    }
                }
            }
            // 排序依赖（after）：指定插件必须先于本插件启动（纯 topo，readiness 无关）。
            for after in &spec.after {
                if after != id && self.specs.contains_key(after) {
                    graph.get_mut(after).unwrap().insert(id.clone());
                }
            }
        }

        // 入度[id] = 有多少提供者必须先于 id。
        let mut indeg: HashMap<String, usize> = self.specs.keys().map(|k| (k.clone(), 0)).collect();
        for (_, succs) in &graph {
            for s in succs {
                *indeg.get_mut(s).unwrap() += 1;
            }
        }

        // Kahn：入度为 0 的入队；同层按插件 id 稳定排序（确定性）。
        let mut queue: VecDeque<String> = indeg
            .iter()
            .filter(|(_, v)| **v == 0)
            .map(|(k, _)| k.clone())
            .collect();
        queue.make_contiguous().sort();

        let mut order: Vec<String> = Vec::with_capacity(self.specs.len());
        while let Some(id) = queue.pop_front() {
            order.push(id.clone());
            let mut succs: Vec<&String> = graph.get(&id).unwrap().iter().collect();
            succs.sort(); // 确定性展开
            for s in succs {
                let d = indeg.get_mut(s).unwrap();
                *d -= 1;
                if *d == 0 {
                    queue.push_back(s.clone());
                }
            }
        }

        if order.len() != self.specs.len() {
            // 有环：剩在 indeg>0 的节点构成环（确定性排序后返回）。
            let mut cycle: Vec<String> = indeg
                .iter()
                .filter(|(_, v)| **v > 0)
                .map(|(k, _)| k.clone())
                .collect();
            cycle.sort();
            return Err(ResolveError::Cycle(cycle));
        }
        Ok(order)
    }

    /// 运行期就绪判定：给定当前已提供的能力集，算出每个插件缺什么。
    /// `missing` 为空 == 就绪（Active）；非空 == WaitingDependencies。
    pub fn readiness(&self, currently_provided: &HashSet<Capability>) -> Vec<Readiness> {
        let mut ids: Vec<&String> = self.specs.keys().collect();
        ids.sort(); // 确定性输出
        let mut out = Vec::with_capacity(ids.len());
        for id in ids {
            let spec = &self.specs[id];
            let missing: Vec<Capability> = spec
                .requires
                .iter()
                .filter(|c| !currently_provided.contains(*c))
                .cloned()
                .collect();
            out.push(Readiness {
                plugin_id: id.clone(),
                missing,
            });
        }
        out
    }

    /// 快照一份当前的 PluginSpec（调试 / 可复验输出）。
    pub fn spec_of(&self, id: &str) -> Option<&PluginSpec> {
        self.specs.get(id)
    }
}