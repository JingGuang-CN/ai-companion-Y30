//! 身份模型。
//!
//! 对应 DSH 的三层身份：
//! - `PluginId`（稳定插件身份）   → 某个插件的稳定标识
//! - `ActivationId`（某次激活实例）→ 该插件**本次**启用的运行实例，重启用时递增
//! - `RegistrationKind`（注册种类）→ 资源类型（服务/事件/UI/提示词/解析器/sidecar…）
//!
//! 关键点：同一个插件重新启用、升级或重试时，应产生**新的** `ActivationId`，
//! 使所有权可以精确到"某一次激活"，revert 只拆该次落的注册。

/// 某次激活实例的唯一标识。由宿主统一分配，单调递增，重启用时递增。
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ActivationId(pub u64);

impl ActivationId {
    /// 稳定来源的自增分配器 —— 生成一个从未用过的 id。
    pub fn next(seq: &mut u64) -> Self {
        let id = Self(*seq);
        *seq += 1;
        id
    }
}

/// 稳定插件身份（稳定标识，不随时间变化）。
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct PluginId(pub String);

/// 注册资源的种类。每种资源在注册表里是一个独立的命名空间。
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum RegistrationKind {
    /// 服务（`{插件id}.{服务名}`）
    Service,
    /// 事件监听
    Event,
    /// UI 侧边栏/页面入口
    UiEntry,
    /// UI 覆盖层 / 背景
    Overlay,
    /// 提示词贡献
    Prompts,
    /// 内容解析器
    Parser,
    /// 后台任务 / 任务句柄（G-07 补缺）：由插件登记的长时间运行任务，接 owner/generation 撤销路径。
    Task,
    /// sidecar 进程句柄
    Sidecar,
}

impl RegistrationKind {
    /// 人类可读名（诊断 / 冲突报告用）。
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Service => "service",
            Self::Event => "event",
            Self::UiEntry => "ui.entry",
            Self::Overlay => "ui.overlay",
            Self::Prompts => "prompts",
            Self::Parser => "parser",
            Self::Task => "task",
            Self::Sidecar => "sidecar",
        }
    }
}

impl std::fmt::Display for RegistrationKind {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.as_str())
    }
}