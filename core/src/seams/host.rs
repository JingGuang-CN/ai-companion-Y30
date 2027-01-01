//! 宿主侧装配门面（HostAssembly）—— 把所有权 / UI / 资源 / 扩展管线 / 运行协调
//! 拼成一个**单一入口**，供真实宿主（Y20 内核/前端）消费，而不是暴露五套 API。
//!
//! 门面提供三种原子操作，正好对应"装载 → 渲染 → 揭膜"：
//!
//! - [`HostAssembly::mount`]：以一个激活实例为单位，把插件装配进去（经持有注入到其作用域）。
//! - [`HostAssembly::render`]：对某目标执行可执行膜，产出 `Run`（帧 + 缺口）。
//! - [`HostAssembly::unmount`]：**一次性揭膜**——UI 入口/覆盖层 + 资源 + 内容动作全部逆序回收，
//!   无需重启宿主；插件贡献随入境消失，底层原貌未被碰过。
//!
//! 内部仍各由 {ui, resources, pipeline} 持有共享登记（`Rc<RefCell<Registry>>`），
//! unmount 只做"把调用收敛到一个方法"，不改变各接缝的纪律（owner 校验/幂等/逆序）。

use crate::seams::activation::PluginActivation;
use crate::seams::apply::{AppliedTarget, OperationRunner, TransformFn};
use crate::seams::coordinator::{Capability, DependencyCoordinator, PluginSpec};
use crate::seams::events::{CapabilityBus, CapabilityChange, ChangeKind, WatchToken};
use crate::seams::extend::{ContentNode, ExtensionPipeline, LayoutRequest};
use crate::seams::identity::ActivationId;
use crate::seams::layout::LayoutCoordinator;
use crate::seams::registry::{RegisterError, Registry};
use crate::seams::resource::ResourceRegistry;
use crate::seams::runtime::{BuiltinDriver, Gap, Run, RunCoordinator, ViewDriver};
use crate::seams::scope::ScopeKind;
use crate::seams::ui::{UiEntry, UiSlotRegistry};
use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

/// 一次 `unmount`（揭膜）的报告：各接缝实际揭掉了多少条。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct UnmountReport {
    /// 揭掉的 UI 入口/覆盖层数。
    pub ui_released: usize,
    /// 揭掉的资源（service/event/prompts/parser）数。
    pub resource_released: usize,
    /// 撤销的内容扩展动作数。
    pub action_reverted: usize,
    /// 揭掉的布局请求数。
    pub layout_released: usize,
}

/// 宿主侧装配门面。
///
/// 关键设计：**UI 与资源共享同一个所有权注册表**（`reg`，`Rc<RefCell>` 单点真源）。
/// `unmount` 只对这张共享表**揭一次膜**，再按句柄种类分组统计 —— 不会因"两套登记表各自
/// dispose"而双扣或漏扣。各接缝的查询（entries_in/provided_capabilities）仍按共享表过滤，
/// 停用后条目随入境统一消失（底层原貌未被碰过）。
pub struct HostAssembly {
    /// 共享所有权注册表（UI + 资源的统一真源）。
    reg: crate::seams::registry::RegistryRef,
    /// UI 接缝（入口/覆盖层）。
    pub ui: UiSlotRegistry,
    /// 资源接缝（service/prompt/parser/event + 依赖能力汇总）。
    pub resources: ResourceRegistry,
    /// 扩展管线（内容动作 + 运行期增量 revert）。
    pub pipeline: ExtensionPipeline,
    /// C 位布局协调器；由门面统一负责揭膜。
    pub layout: LayoutCoordinator,
    /// 依赖协调器（拓扑/就绪判定）。由 `PluginSpec` 构建。
    coordinator: DependencyCoordinator,
    /// 激活 id 分配器（自增）—— 门面统一派发 id，保证唯一（G-08 补缺）。
    next_id: u64,
    /// 记名在用的激活 id。`mount` 对重复 id 拒绝（G-08 补缺）。
    used_ids: HashSet<ActivationId>,
    /// 内容→渲染键的驱动器。默认内置；可用 [`HostAssembly::with_driver`] 注入自定义扩展（G-04 补缺）。
    driver: Box<dyn ViewDriver>,
    /// 已知锚点前缀（G-06 锚点封闭）：以这些前缀开头的目标才被渲染；否则转 `Gap`。
    known_anchors: Vec<&'static str>,
    /// 操作执行器（G-01 补缺）：把 Wrap/Transform 等操作真正应用到目标，并执行注册的转换器。
    operation: OperationRunner,
    /// 各锚点已被采纳的基态内容（宿主/前端提供）——`Wrap` 包裹、`Transform` 转换的对象（G-01）。
    anchor_base: HashMap<String, Vec<ContentNode>>,
    /// 能力变化事件总线（G-05 补缺）：提供者服务 register/unmount 时发布事件，
    /// 订阅的消费者被主动推送（Waiting↔Active），无需宿主反复重查能力集。
    cap_events: CapabilityBus,
    /// 共享暂停集合（G-09 补缺）：`pause` 时插入，`resume`/`unmount` 时移除；
    /// 与 `ui` / `resources` 共享同一份 `Rc`，使查询层能按暂停状态过滤。
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
}

/// 门面默认承兑的稳定锚点前缀（G-06 锚点封闭）。插件向未知目标提交的动作按 `Gap` 上报，
/// 而非被当成普通分桶静默接受 —— 前端运行时 / 宿主可见到"未知锚点"诊断。
///
/// 集合 = 宿主自有的稳定根锚点域（顶层根 / 各消息区 / 编辑器 / 侧栏 / 覆盖层 / 舞台 / HUD）。
/// 不在任何前缀内的目标一律按 `Gap` 拒绝；宿主可用 [`HostAssembly::add_anchor`] 追加自定义前缀。
pub const DEFAULT_ANCHOR_PREFIXES: &[&str] = &[
    "app.", "workspace.", "sidebar.",
    "chat.", "composer.", "core.", "agent.",
    "background", "overlay", "actor-stage", "hud.",
];

impl HostAssembly {
    /// 以一个插件规格集构建门面（用于依赖协调）。
    pub fn with_specs(specs: Vec<PluginSpec>) -> Self {
        let reg = Registry::new_shared();
        let paused_owners: Rc<RefCell<HashSet<ActivationId>>> =
            Rc::new(RefCell::new(HashSet::new()));
        Self {
            reg: reg.clone(),
            ui: UiSlotRegistry::with_paused_owners(reg.clone(), Rc::clone(&paused_owners)),
            resources: ResourceRegistry::with_paused_owners(reg, Rc::clone(&paused_owners)),
            // G-09 修正：扩展管线也共享同一份暂停集合 —— pause 才真正"全线"生效
            // （UI 入口/覆盖层 + 资源 + 内容动作一起被隐藏），不再只对 UI/资源生效。
            pipeline: ExtensionPipeline::with_paused_owners(Rc::clone(&paused_owners)),
            layout: LayoutCoordinator::new(),
            coordinator: DependencyCoordinator::new(specs),
            next_id: 0,
            used_ids: HashSet::new(),
            driver: Box::new(BuiltinDriver),
            known_anchors: DEFAULT_ANCHOR_PREFIXES.to_vec(),
            operation: OperationRunner::new(crate::seams::apply::TransformRegistry::new()),
            anchor_base: HashMap::new(),
            cap_events: CapabilityBus::new(),
            paused_owners,
        }
    }

    /// 覆盖默认驱动器，注入自定义 [`ViewDriver`]（G-04 补缺）。
    /// 一旦注入，门面 `render` 便能用它表达 `Custom` 等节点，不再恒产 `Gap`。
    pub fn with_driver(mut self, driver: impl ViewDriver + 'static) -> Self {
        self.driver = Box::new(driver);
        self
    }

    /// 追加一个已知锚点前缀（G-06 锚点封闭；默认已含 [`DEFAULT_ANCHOR_PREFIXES`]）。
    /// 以该前缀开头的目标才会被渲染出帧，否则转 `Gap`。
    pub fn add_anchor(&mut self, prefix: impl Into<String>) -> &mut Self {
        let prefix = prefix.into();
        // 转成 'static 以贴合字段类型（前缀来自宿主固定列表）。
        self.known_anchors.push(Box::leak(prefix.into_boxed_str()));
        self
    }

    /// 门面统一派发一个从未用过的 ActivationId（G-08 补缺）。
    pub fn allocate_id(&mut self) -> ActivationId {
        let id = ActivationId::next(&mut self.next_id);
        id
    }

    /// 建一个新激活实例（门面默认签名：分配唯一 id）。
    pub fn new_activation(&mut self, plugin_id: impl Into<String>) -> PluginActivation {
        PluginActivation::new(self.allocate_id(), plugin_id)
    }

    /// 统一装配一个激活：记名其 id（重复则拒绝，G-08 补缺）；已在 `paused` 状态被拒绝。
    /// 之后该激活经 `register_* / add_entry / pipeline.submit / claim_layout` 逐接缝装配，
    /// 一次 `unmount` / `dispose` 揭膜（G-09 补缺）。
    pub fn mount(&mut self, act: &mut PluginActivation) -> Result<(), RegisterError> {
        if act.is_paused() {
            return Err(RegisterError::ActivationIdInUse {
                id: act.id(),
                plugin_id: act.plugin_id().to_string(),
            });
        }
        if self.used_ids.contains(&act.id()) {
            return Err(RegisterError::ActivationIdInUse {
                id: act.id(),
                plugin_id: act.plugin_id().to_string(),
            });
        }
        self.used_ids.insert(act.id());
        Ok(())
    }

    /// 挂起一个激活（G-09 补缺）：标记 paused，并把该激活 id 推入共享暂停集合；
    /// 查询层据此隐藏其资源与 UI 条目。
    pub fn pause(&mut self, act: &mut PluginActivation) {
        act.pause();
        self.paused_owners.borrow_mut().insert(act.id());
    }

    /// 恢复一个激活（G-09 补缺）：清除 paused 标记，并从共享暂停集合中移除。
    pub fn resume(&mut self, act: &mut PluginActivation) {
        act.resume();
        self.paused_owners.borrow_mut().remove(&act.id());
    }

    /// 显式揭膜（G-09 补缺）：等价于一次 `unmount`，并归还记名的 id（揭膜后 id 可复用）。
    pub fn dispose(&mut self, act: &mut PluginActivation) -> UnmountReport {
        let report = self.unmount(act);
        self.used_ids.remove(&act.id());
        report
    }

    /// 把插件挂上：向激活作用域注入启动所需的引用（scoped DI 宿主侧装配）。
    pub fn inject(
        &self,
        act: &mut PluginActivation,
        kind: ScopeKind,
        name: impl Into<String>,
        value: impl Into<String>,
    ) {
        act.inject(kind, name, value);
    }

    /// 静态拓扑顺序（提供者先于消费者）；有环返回 Err（不 panic）。
    pub fn topo_order(&self) -> Result<Vec<String>, crate::seams::coordinator::ResolveError> {
        self.coordinator.topo_order()
    }

    /// 运行期就绪判定：给定当前已提供能力集，算每个插件缺什么。
    pub fn readiness(
        &self,
        provided: &std::collections::HashSet<crate::seams::coordinator::Capability>,
    ) -> Vec<crate::seams::coordinator::Readiness> {
        self.coordinator.readiness(provided)
    }

    /// 存活服务能力名集合 —— 喂给 `readiness` 即完成"服务接缝 × 依赖协调"联动。
    pub fn provided_capabilities(
        &self,
    ) -> Vec<crate::seams::coordinator::Capability> {
        self.resources.provided_capabilities()
    }

    /// 对某目标执行可执行膜（门面持有的驱动器），产出帧 + 缺口。
    ///
    /// G-04：驱动器由 [`HostAssembly::with_driver`] 注入，不再硬编码内置；
    /// G-06：目标若不以任何已知锚点前缀开头，直接产 `Gap`（锚点封闭），不静默当作普通分桶。
    pub fn render(&self, target: &str) -> Run {
        let known = self.known_anchors.iter().any(|p| target.starts_with(p));
        if !known {
            return Run {
                frames: Vec::new(),
                gaps: vec![Gap {
                    source: "(host)".into(),
                    sequence: 0,
                    target: target.to_string(),
                    variant: "unknown-anchor".into(),
                    message: format!(
                        "目标锚点 `{target}` 不在宿主已知锚点前缀内（G-06 锚点封闭），拒绝渲染"
                    ),
                }],
            };
        }
        RunCoordinator::new(self.driver.as_ref()).run(&self.pipeline, target)
    }

    /// 揭膜门面：停用一个激活 = UI + 资源 + 内容动作一并逆序回收。
    /// 幂等：重复 unmount 同一激活返回全 0。
    ///
    /// G-05 补缺：揭膜前记录仍存活的服务能力，揭膜后对比出「净撤下的能力」并向能力事件
    /// 总线发布 [`Removed`]，使订阅的消费者自动从 Active → Waiting（无需宿主反复重查）。
    pub fn unmount(&mut self, act: &mut PluginActivation) -> UnmountReport {
        let before: std::collections::HashSet<Capability> =
            self.resources.provided_capabilities().into_iter().collect();
        // 对共享注册表揭一次膜，再按种类分组统计（避免两套登记表各自 dispose 造成双扣/漏扣）。
        let d = act.dispose_detailed(&mut self.reg.borrow_mut());
        // G-09 纪律补全（隐形状态炸弹修复）：unmount 必须把该激活移出共享暂停集合。
        // 否则"pause 后 unmount"会让 id 永远残留在暂停集合里 —— 该 id 一旦被复用
        // （`dispose` 显式归还 id 复用），新激活会"看似全新、实则被隐身穿了一层
        // 暂停"，查询层查不到它的任何条目（Bug 不会消失，只会以另一种方向体现）。
        self.paused_owners.borrow_mut().remove(&act.id());
        let after: std::collections::HashSet<Capability> =
            self.resources.provided_capabilities().into_iter().collect();
        for cap in before.difference(&after).cloned() {
            self.cap_events.publish(&CapabilityChange {
                capability: cap,
                kind: ChangeKind::Removed,
            });
        }
        let action_reverted = self.pipeline.dispose_owner(act.id());
        let layout_released = self.layout.dispose_owner(act.id());
        UnmountReport {
            ui_released: d.ui,
            resource_released: d.resource,
            action_reverted,
            layout_released,
        }
    }

    /// 门面便捷注册：一条入口声明（等价于 `self.ui.claim_entry`）。
    pub fn add_entry(
        &self,
        act: &mut PluginActivation,
        entry: UiEntry,
    ) -> Result<(), crate::seams::registry::RegisterError> {
        self.ui.claim_entry(act, entry)
    }

    /// 门面便捷登记布局请求，确保布局也属于同一个激活实例。
    pub fn claim_layout(&mut self, act: &mut PluginActivation, request: LayoutRequest) -> LayoutRequest {
        self.layout.claim(act.id(), request)
    }

    /// 登记一个 `Transform` 转换器（G-01 补缺），供 `Transform` 操作执行时调用。
    pub fn register_transform(
        &mut self,
        name: impl Into<String>,
        f: TransformFn,
    ) {
        self.operation.transforms().register(name, f);
    }

    /// 声明某锚点已被采纳的基态内容（G-01 补缺）。`Wrap` 包裹、`Transform` 转换都作用于它。
    pub fn adopt(&mut self, target: impl Into<String>, content: Vec<ContentNode>) {
        self.anchor_base.insert(target.into(), content);
    }

    /// 对某目标执行「应用操作」（G-01 补缺）：以该锚点已被采纳的基态为对象，按解析出的
    /// 有序动作执行操作语义，产出 `Effect`（前端据此渲染）。无操作语义时 `effects` 为空。
    pub fn apply(&self, target: &str) -> AppliedTarget {
        let base: &[ContentNode] = self
            .anchor_base
            .get(target)
            .map_or(&[][..], |v| v.as_slice());
        let res = self.pipeline.resolve(target);
        self.operation.apply(base, &res.ordered)
    }

    /// 订阅某能力的变化（G-05 补缺）：提供者注册/停用时消费者被主动推送，据此重算就绪，
    /// 无需宿主反复重查能力集。返回手牌，供 [`HostAssembly::unwatch_capability`] 精确退订。
    pub fn watch_capability<F>(&mut self, capability: Capability, observer: F) -> WatchToken
    where
        F: FnMut(&CapabilityChange) + 'static,
    {
        self.cap_events.watch(capability, Box::new(observer))
    }

    /// 精确退订一个能力订阅（G-05 补缺；幂等）。
    pub fn unwatch_capability(&mut self, capability: &Capability, token: WatchToken) {
        self.cap_events.unwatch(capability, token);
    }

    /// 便捷登记一个服务（G-05 补缺）：登记成功即向能力事件总线发布 [`Added`]，
    /// 使订阅该能力的消费者自动从 Waiting → Active。
    pub fn register_service(
        &mut self,
        act: &mut PluginActivation,
        service: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.resources.register_service(act, service, note)?;
        let cap = Capability(service.to_string());
        self.cap_events.publish(&CapabilityChange {
            capability: cap,
            kind: ChangeKind::Added,
        });
        Ok(())
    }
}