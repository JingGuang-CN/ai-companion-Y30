//! 资源接缝 —— service / prompt / parser / event 统一纳入所有权。
//!
//! 阶段 0 已论证"注册 = 在共享 Registry 占所有权句柄 → 推入 PluginActivation →
//! 停用 = 逆序揭膜"。阶段 1 在 UI 重构了入口/覆盖层；本模块把其余四类资源
//! （服务 / 提示词 / 解析器 / 事件订阅）也用同一套所有权走廊收编：
//!
//! - [`ResourceRegistry::register_*`] 在共享 [`Registry`] 上申请句柄并推入属主
//!   `PluginActivation`，同时登记一份渲染/消费用元数据。
//! - 消费端查询（[`services`]/[`prompts`]/[`parsers`]/[`events`]）经共享 Registry 过滤，
//!   只返回**仍存活**条目 → 插件停用后其资源自动消失（揭膜），无需单独擦除。
//! - [`provided_capabilities`] 汇总存活服务的能力名，可直接喂给
//!   [`DependencyCoordinator::readiness`]，让"服务接缝"与"动态依赖"真正联动：
//!   提供者注册 → 消费者从 Waiting 变 Active；提供者停用 → 消费者回 Waiting。

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use crate::seams::activation::PluginActivation;
use crate::seams::coordinator::Capability;
use crate::seams::identity::{ActivationId, RegistrationKind};
use crate::seams::registry::{RegisterError, Registry, RegistryRef};

/// 一条已注册、且仍存活的资源（供消费端使用）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Registered {
    /// 资源 target（唯一，如服务名 `core.store`、提示词 id、事件主题、解析器名）。
    pub target: String,
    /// 供消费/诊断的人类可读说明。
    pub note: String,
}

/// 元数据（按所有权键存放，供消费端反查）。
struct Meta {
    note: String,
}

/// 资源接缝注册表（service / prompt / parser / event 四类统一）。
///
/// 内部持有共享 [`Registry`]（所有权） + 一份元数据表（消费所需）。
pub struct ResourceRegistry {
    reg: RegistryRef,
    meta: Rc<RefCell<HashMap<(RegistrationKind, String), Meta>>>,
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
}

impl ResourceRegistry {
    pub fn new(reg: RegistryRef) -> Self {
        Self {
            reg,
            meta: Rc::new(RefCell::new(HashMap::new())),
            paused_owners: Rc::new(RefCell::new(HashSet::new())),
        }
    }

    /// 注入外部管理的暂停集合（由 `HostAssembly` 统一持有并更新）。
    pub fn with_paused_owners(
        reg: RegistryRef,
        paused: Rc<RefCell<HashSet<ActivationId>>>,
    ) -> Self {
        Self {
            reg,
            meta: Rc::new(RefCell::new(HashMap::new())),
            paused_owners: paused,
        }
    }

    fn claim(
        &self,
        act: &mut PluginActivation,
        kind: RegistrationKind,
        target: &str,
        note: String,
    ) -> Result<(), RegisterError> {
        let handle = act.register(&mut self.reg.borrow_mut(), kind, target)?;
        self.meta
            .borrow_mut()
            .insert((kind, handle.target.clone()), Meta { note });
        Ok(())
    }

    /// 注册一个服务（target 即 capability 名，如 `core.store`）。
    pub fn register_service(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Service, target, note.into())
    }

    /// 注册一个提示词贡献。
    pub fn register_prompt(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Prompts, target, note.into())
    }

    /// 注册一个内容解析器。
    pub fn register_parser(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Parser, target, note.into())
    }

    /// 注册一个事件订阅。
    pub fn register_event(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Event, target, note.into())
    }

    /// 注册一个后台任务句柄（G-07 补缺）：把长时间运行的任务纳入所有权，key 即任务名（如 `plugin.worker`）。
    /// 停用（`dispose`/`PluginActivation` 逆序揭膜）时经共享 Registry 单点撤销，无需手工擦除。
    pub fn register_task(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Task, target, note.into())
    }

    /// 停用某激活实例：经**共享注册表**逆序揭膜其全部登记的资源。
    pub fn dispose(&self, act: &mut PluginActivation) -> usize {
        act.dispose(&mut self.reg.borrow_mut())
    }

    fn live(&self, kind: RegistrationKind) -> Vec<Registered> {
        // 快照阶段：先在同一短期作用域内完成"陈旧键收集"，作用域结束借用即刻释放，
        // 之后才 `borrow_mut` 清表 —— 结构上杜绝 "借用还活着时就改同一张共享表" 的
        // RefCell 双借用 panic（原实现靠手工 drop 编排，属"隐形炸弹"：一处漏 drop 即炸）。
        let stale: Vec<(RegistrationKind, String)> = {
            let reg = self.reg.borrow();
            let meta = self.meta.borrow();
            meta.keys()
                .filter(|key| !reg.contains(&key.0, &key.1))
                .cloned()
                .collect()
        };
        if !stale.is_empty() {
            self.meta.borrow_mut().retain(|key, _| !stale.contains(key));
        }
        // 查询阶段：只读借用全部收在块内（不同单元格，只读并行安全；块结束一并释放）。
        let mut v: Vec<Registered> = {
            let reg = self.reg.borrow();
            let paused = self.paused_owners.borrow();
            let meta = self.meta.borrow();
            meta.iter()
                .filter_map(|(key, m)| {
                    if key.0 != kind || !reg.contains(&key.0, &key.1) {
                        return None;
                    }
                    let owner = reg.owner_of(&key.0, &key.1);
                    if owner.map_or(false, |id| paused.contains(&id)) {
                        return None;
                    }
                    Some(Registered {
                        target: key.1.clone(),
                        note: m.note.clone(),
                    })
                })
                .collect()
        };
        v.sort_by(|a, b| a.target.cmp(&b.target)); // 确定性
        v
    }

    /// 仍存活的服务。
    pub fn services(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Service)
    }

    /// 仍存活的提示词贡献。
    pub fn prompts(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Prompts)
    }

    /// 仍存活的解析器。
    pub fn parsers(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Parser)
    }

    /// 仍存活的事件订阅。
    pub fn events(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Event)
    }

    /// 仍存活的后台任务句柄（G-07 补缺）。
    pub fn tasks(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Task)
    }

    /// 存活服务的能力名集合 —— 直接喂给 `DependencyCoordinator::readiness`。
    pub fn provided_capabilities(&self) -> Vec<Capability> {
        self.services()
            .into_iter()
            .map(|s| Capability(s.target))
            .collect()
    }
}

impl Default for ResourceRegistry {
    fn default() -> Self {
        Self::new(Registry::new_shared())
    }
}