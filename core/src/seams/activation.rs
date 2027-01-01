//! 插件激活（PluginActivation）：每个插件 = 一个可逆作用域。
//!
//! Activation 保存本次激活注册的**全部句柄**（按注册先后顺序）。停用/回滚时
//! 按**逆序（LIFO）**释放 —— 后注册的先揭，逐条 owner 校验拆除。这对应"揭膜"：
//! 只拆自己这次落的，且因 `handles` 逐条弹出后清空，释放天然**幂等**。
//!
//! 部分失败回滚：构建期间若某一步失败，直接调用 `dispose` 会把已注册的句柄
//! 全部回收，回到 "空作用域"（即"从未发生过"的底层原貌）。

use crate::seams::handle::RegistrationHandle;
use crate::seams::identity::{ActivationId, RegistrationKind};
use crate::seams::registry::{RegisterError, Registry};
use crate::seams::scope::{Scope, ScopeKind};

/// 某个插件的一次激活实例（可逆作用域）。
#[derive(Debug, Clone)]
pub struct PluginActivation {
    /// 本次激活的 id（重启用时递增）。
    id: ActivationId,
    /// 稳定插件身份。
    plugin_id: String,
    /// 本次激活登记的句柄，按注册顺序（push）保存；释放逆序（pop）。
    handles: Vec<RegistrationHandle>,
    /// 宿主显式注入的作用域引用；`dispose` 时一并揭膜（清空）。
    scope: Scope,
    /// 构建是否已失败（供 FailureSupervisor 状态报告用）。
    failed: bool,
    /// 是否被宿主挂起（暂停）。pause 后其贡献对消费端【隐藏/挂起】；resume 恢复。
    /// 揭膜（dispose）后归 false。属装配门面负责的"激活级状态"（G-09 补缺）。
    paused: bool,
}

impl PluginActivation {
    /// 创建一次新的激活实例（传入已分配且未使用过的 ActivationId）。
    pub fn new(id: ActivationId, plugin_id: impl Into<String>) -> Self {
        Self {
            id,
            plugin_id: plugin_id.into(),
            handles: Vec::new(),
            scope: Scope::new(),
            failed: false,
            paused: false,
        }
    }

    pub fn id(&self) -> ActivationId {
        self.id
    }

    pub fn plugin_id(&self) -> &str {
        &self.plugin_id
    }

    /// 本次激活成功注册的句柄数。
    pub fn handle_count(&self) -> usize {
        self.handles.len()
    }

    /// 本次激活是否已标记失败。
    pub fn is_failed(&self) -> bool {
        self.failed
    }

    /// 是否处于挂起（暂停）状态。
    pub fn is_paused(&self) -> bool {
        self.paused
    }

    /// 挂起本次激活：pause 后其贡献对消费端隐藏/挂起（不参与渲染/装配），不释放资源。
    pub fn pause(&mut self) {
        self.paused = true;
    }

    /// 恢复本次激活：贡献重新对消费端可见。
    pub fn resume(&mut self) {
        self.paused = false;
    }

    pub fn mark_failed(&mut self) {
        self.failed = true;
    }

    /// 暴露作用域，供宿主在 apply 期间注入引用。
    pub fn scope(&self) -> &Scope {
        &self.scope
    }

    /// 以本 Activation 为属主，在作用域内注入一条引用（要有 `&mut self` → `scope_mut`）。
    pub fn inject(&mut self, kind: ScopeKind, name: impl Into<String>, value: impl Into<String>) {
        self.scope.provide(kind, name, value);
    }

    /// 以本 Activation 为属主注册一个资源；重复注册由 Registry 诊断并返回错误。
    pub fn register(
        &mut self,
        registry: &mut Registry,
        kind: RegistrationKind,
        target: impl Into<String>,
    ) -> Result<RegistrationHandle, RegisterError> {
        let handle = registry.register(self.id, kind, target)?;
        self.handles.push(handle.clone());
        Ok(handle)
    }

    /// 逆序释放本次激活注册的全部句柄（揭膜），并清空注入的作用域引用（同揭膜）。
    /// 返回实际拆掉的条数；重复调用返回 0（幂等，handles 已清空）。
    /// 揭膜即"回到从未发生"的原貌：`paused` / `failed` 激活级标志一并复位，
    /// 避免"暂停的激活被 dispose 后、同 id 复用时仍带着暂停标志"的隐形状态继承。
    pub fn dispose(&mut self, registry: &mut Registry) -> usize {
        let mut released = 0;
        while let Some(h) = self.handles.pop() {
            if registry.unregister(&h) {
                released += 1;
            }
        }
        self.scope.clear();
        self.paused = false;
        released
    }

    /// 逆序释放并**按种类分组统计**（供宿主侧门面做一次揭膜 + 精确分类报告）。
    /// `ui` 计 UiEntry/Overlay，`resource` 计 Service/Event/Prompts/Parser，其余入 `other`。
    /// 仍幂等：重复调用返回全 0；跨表拆除失败的句柄（不再该表）也算已弹出、不计成功。
    pub fn dispose_detailed(&mut self, registry: &mut Registry) -> Disposed {
        let mut d = Disposed::default();
        while let Some(h) = self.handles.pop() {
            if !registry.unregister(&h) {
                continue; // 该句柄不在当前表（跨接缝借用），不计数但已被弹出
            }
            use RegistrationKind::*;
            match h.kind {
                UiEntry | Overlay => d.ui += 1,
                Service | Event | Prompts | Parser => d.resource += 1,
                // Task/Sidecar 进程类句柄不在 ui/resource 列，统一计入 other（G-07 补缺）。
                Task | Sidecar => d.other += 1,
            }
        }
        self.scope.clear();
        self.paused = false; // 揭膜即复位激活级暂停标志（同 dispose）
        d
    }
}

/// 一次揭膜的按类统计（供 [`HostAssembly::unmount`] 报告）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Disposed {
    /// 揭掉的 UI 入口/覆盖层数。
    pub ui: usize,
    /// 揭掉的 service/event/prompts/parser 资源数（sidecar 不在此列）。
    pub resource: usize,
    /// 其它（sidecar 进程句柄）。
    pub other: usize,
}