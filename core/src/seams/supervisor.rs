//! 监督器（FailureSupervisor）—— 把"装配一批插件"做成受监督的过程。
//!
//! 依赖协调（[`crate::seams::coordinator`]）只给出装配**顺序**，不保证每个都装得上。
//! 本模块把逐一台装配包一层策略：失败按策略处置，并给出量化结果供上层做诊断/恢复。
//!
//! 三种语义：
//! - [`FailurePolicy::EmergencyStop`]：任一失败即**急停**，不再尝试后续（一键停机语义）。
//! - [`FailurePolicy::RollbackFailed`]：失败者立即回滚隔离，**其余照常装配**（弹性）。
//! - 「恢复」不是第三种互斥策略，而是对 [`SupervisorOutcome::failed`] 的**重试**：
//!   把失败的那几个 id 再喂给 [`FailureSupervisor::supervise`] 即可 —— 失败者往往因
//!   依赖补齐 / 临时故障恢复而转成功，重跑同一循环即"恢复"。
//!
//! 说明：监督器只是状态机骨架；真正回滚哪张表（Registry / Pipeline / UI）由宿主把
//! `rollback` 闭包接到 [`crate::seams::host::HostAssembly`] 上。这里保持行为中立可测。

/// 失败时的处置策略。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FailurePolicy {
    /// 任一失败 -> 急停，不再尝试后续。
    EmergencyStop,
    /// 失败者回滚隔离，其余照常。
    RollbackFailed,
}

/// 某次 `supervise` 的量化结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SupervisorOutcome {
    /// 尝试装配的插件数（含失败）。
    pub attempted: usize,
    /// 成功装配的插件 id（按装配顺序）。
    pub succeeded: Vec<String>,
    /// 失败的插件及原因。
    pub failed: Vec<SupervisorFailure>,
    /// 是否急停（`succeeded + failed < attempted`，说明有插件未被尝试）。
    pub stopped_early: bool,
}

impl Default for SupervisorOutcome {
    fn default() -> Self {
        Self { attempted: 0, succeeded: Vec::new(), failed: Vec::new(), stopped_early: false }
    }
}

impl SupervisorOutcome {
    /// 「恢复」入口：但前失败的插件 id 列表，可直接再喂给 `supervise` 重试。
    pub fn failed_ids(&self) -> Vec<String> {
        self.failed.iter().map(|f| f.plugin_id.clone()).collect()
    }
}

/// 单个失败插件的诊断。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SupervisorFailure {
    pub plugin_id: String,
    pub reason: String,
}

/// 监督器：携带一种策略，可对整个装配批次逐一台门。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FailureSupervisor {
    pub policy: FailurePolicy,
}

impl FailureSupervisor {
    pub fn new(policy: FailurePolicy) -> Self {
        Self { policy }
    }

    /// 依 `order` 逐个装配（`try_mount`），失败按 `policy` 处置并调用 `rollback` 隔离失败者。
    ///
    /// - `try_mount(plugin_id)`：装配尝试，`Ok(())` 成功，`Err(reason)` 失败。
    /// - `rollback(plugin_id)`：失败时立即回滚该插件的已落资源（揭膜）。
    pub fn supervise<M, R>(
        &self,
        order: impl IntoIterator<Item = String>,
        try_mount: M,
        mut rollback: R,
    ) -> SupervisorOutcome
    where
        M: Fn(&str) -> Result<(), String>,
        R: FnMut(&str),
    {
        let mut o = SupervisorOutcome::default();
        for id in order {
            o.attempted += 1;
            match try_mount(&id) {
                Ok(()) => o.succeeded.push(id),
                Err(reason) => {
                    rollback(&id);
                    o.failed.push(SupervisorFailure { plugin_id: id.clone(), reason });
                    if matches!(self.policy, FailurePolicy::EmergencyStop) {
                        o.stopped_early = true;
                        break;
                    }
                }
            }
        }
        o
    }
}