//! 作用域注入 —— 宿主在 apply 阶段把资源「注入」进插件作用域。
//!
//! 插件只持有**被注入**的引用（`provided`），不直接抓全局；`dispose` 时清空作用域，
//! 被注入的引用随之全部释放 —— 注入本身也是一层「膜」：插件不留全局副作用，
//! 卸载即揭，底层原貌从未被动过。这与 `PluginActivation` 句柄走廊同构，
//! 只是资源不是"占用槽位"，而是"显式注入的引用"。
//!
//! 作用域按某次激活实例 [...] 编制，由 [`crate::seams::activation::PluginActivation`]
//! 持有并随 `dispose` 一并揭膜（同见 activation.rs）。

/// 被注入引用的类别。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ScopeKind {
    /// 服务能力（如 `core.store`）
    Service,
    /// 配置项
    Config,
    /// 其它资源（如侧边栏 entry id、渲染舱资源路径等）
    Resource,
}

/// 一条被注入的引用（按 kind+name 定位，value 是宿主的句柄/描述）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ScopedRef {
    pub kind: ScopeKind,
    pub name: String,
    pub value: String,
}

/// 插件激活的作用域。
///
/// 只在 apply 期间由宿主 `provide` 填充；`clear` 一次性释放全部注入引用（揭膜）。
#[derive(Debug, Clone, Default)]
pub struct Scope {
    provided: Vec<ScopedRef>,
}

impl Scope {
    pub fn new() -> Self {
        Self::default()
    }

    /// 注入一条引用（同名同类别仅保留最后一次，视为宿主决定的最终供应）。
    pub fn provide(&mut self, kind: ScopeKind, name: impl Into<String>, value: impl Into<String>) {
        let name = name.into();
        self.provided.retain(|r| r.kind != kind || r.name != name);
        self.provided.push(ScopedRef {
            kind,
            name,
            value: value.into(),
        });
    }

    /// 查询被注入的引用值。
    pub fn get(&self, kind: ScopeKind, name: &str) -> Option<&str> {
        self.provided
            .iter()
            .find(|r| r.kind == kind && r.name == name)
            .map(|r| r.value.as_str())
    }

    /// 已注入的引用总数。
    pub fn len(&self) -> usize {
        self.provided.len()
    }

    pub fn is_empty(&self) -> bool {
        self.provided.is_empty()
    }

    /// 一次性释放全部注入引用（=== 揭膜）。调用后作用域回到"从未注入过"。
    pub fn clear(&mut self) {
        self.provided.clear();
    }
}