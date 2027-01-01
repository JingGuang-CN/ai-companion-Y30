//! 扩展能力 —— 内容扩展协议 + 统一的扩展管线。
//!
//! 对应 Copilot 架构的 §5（扩展目标/操作/内容/生命周期）与 §14（内容管线）。
//! 目的是"这层膜几乎可以渲染任何插件带来的东西"：
//! 插件不直接改宿主 DOM/源码，而是向宿主提交结构化的 [`ContentAction`]；
//! 宿主 [`ExtensionPipeline::resolve`] 按**确定性规则**产出最终动作序列，
//! 并对**互斥/不可组合**的动作做**冲突诊断**（不静默覆盖）。
//!
//! 阶段 1 只建协议与管线骨架（类型 + 确定性排序 + 冲突报告），
//! 实际渲染/布局由后续阶段（C 类协调器 / PageRuntime）承接。

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use crate::seams::identity::ActivationId;

/// 稳定页面目标（宿主承诺的扩展锚点，如 `chat.message.actions`）。
pub type TargetId = String;

/// 内容扩展对目标节点执行的操作。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Operation {
    /// 追加内容到目标末尾
    Append,
    /// 插到目标开头
    Prepend,
    /// 替换目标
    Replace,
    /// 包裹目标
    Wrap,
    /// 转换目标数据/结构
    Transform,
    /// 只监听，不改变结果
    Observe,
    /// 拒绝当前流程
    Veto,
}

/// 内容动作所处阶段。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Phase {
    /// 渲染前
    BeforeRender,
    /// 渲染后
    AfterRender,
    /// 交互触发时
    OnAction,
}

impl Phase {
    fn rank(&self) -> u8 {
        match self {
            Self::BeforeRender => 0,
            Self::AfterRender => 1,
            Self::OnAction => 2,
        }
    }
}

/// 扩展生命周期。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ExtensionLifetime {
    /// 页面创建前准备，随宿主常驻
    Permanent,
    /// 运行期持续生效，停用时撤销
    SemiPermanent,
    /// 绑定单条消息/请求/任务，结束后自动清理
    Temporary,
}

/// 跨进程插件的结构化内容节点。
#[derive(Debug, Clone, PartialEq)]
pub enum ContentNode {
    /// 纯文本
    Text(String),
    /// Markdown 文本
    Markdown(String),
    /// HTML 片段
    HtmlFragment(String),
    /// iframe 渲染舱（立绘/Live2D/任意动态内容）
    IframePanel(String),
    /// 图片
    Image(String),
    /// 视频
    Video(String),
    /// 音频
    AudioControl(String),
    /// 按钮（标签 + 动作）
    Button { label: String, action: String },
    /// 数据视图
    DataView(String),
    /// 开放式自定义节点（name + 原始载荷）。
    ///
    /// 这是「协议不封顶」的证明：任何一个未来变体都能作为 `Custom` 表达，
    /// 由新注册的 [`crate::seams::runtime::ViewDriver`] 决定怎么渲染；
    /// 内置驱动表达不了时上报 [`Gap`]（宿主协议不足），而不是要求插件迁就宿主。
    Custom { name: String, payload: String },
}

/// 一条内容扩展动作。
#[derive(Debug, Clone, PartialEq)]
pub struct ContentAction {
    /// 目标锚点。
    pub target: TargetId,
    /// 操作。
    pub operation: Operation,
    /// 内容。
    pub content: ContentNode,
    /// 阶段。
    pub phase: Phase,
    /// 优先级（高者先应用）。
    pub priority: i32,
    /// 生命周期。
    pub lifetime: ExtensionLifetime,
    /// 提交者插件 id（确定性 TieBreak 用）。
    pub source_plugin: String,
    /// 提交先后序号（宿主分配，确定性 TieBreak 的兜底）。
    pub sequence: u64,
}

/// 同目标上的冲突诊断结果（不静默覆盖，交给 C 类协调器/用户）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Conflict {
    pub target: TargetId,
    pub operation: Operation,
    pub left: String,
    pub right: String,
}

/// C 位领域协调器（Director，G-12 补缺）：在 `resolve` 的冲突诊断之后**接管**最终采纳，
/// 决定留下哪几条动作（接受 / 合并 / 否决）。**不静默覆盖**：落选者仍保留在 `resolve`
/// 的原 `ordered` 输入里，由协调器显式选边。缺省用 [`NoDirector`]（只诊断不接管）。
pub trait Director {
    /// 给定目标、诊断冲突前的有序动作与冲突列表，返回最终采纳的动作子序列。
    fn decide(&self, target: &str, ordered: Vec<ContentAction>, conflicts: &[Conflict]) -> Vec<ContentAction>;
}

/// 缺省协调器：不做任何接管，等价于「只诊断，冲突处置交给前端运行时」。
pub struct NoDirector;

impl Director for NoDirector {
    fn decide(&self, _target: &str, ordered: Vec<ContentAction>, _conflicts: &[Conflict]) -> Vec<ContentAction> {
        ordered
    }
}

/// 统一的扩展管线：收拢所有扩展动作，按确定性规则解析 + 冲突诊断。
///
/// 阶段 3：`submit` 的动作与提交者 [`ActivationId`] 绑定（按提交顺序记录），
/// 支持**运行期增量** `revert_one` / `dispose_owner` —— 停用某个插件 = 逆序揭膜
/// 它提交的动作，无需重启宿主。`resolve` 只把"仍存活"的动作纳入排序与冲突诊断。
///
/// G-09 补缺（已修正）：管线与 `ui` / `resources` 共享**同一份**暂停集合
/// （[`ExtensionPipeline::with_paused_owners`] 注入）。`resolve` 会隐藏挂起中激活
/// 的内容动作（激活侧只隐藏、不释放），`resume` 后自动恢复 —— pause 不再只对
/// UI/资源生效、对内容动作失效。
#[derive(Debug, Default)]
pub struct ExtensionPipeline {
    actions: Vec<ContentAction>,
    /// 提交者 -> 该提交者按提交顺序保存的动作序号（`revert_one` 逆序进行）。
    by_owner: HashMap<ActivationId, Vec<u64>>,
    /// 绑定键（G-03 补缺）-> 按提交顺序保存的动作序号。Temporary 动作可绑定
    /// message/request/task/overlay 键，任务结束用 [`ExtensionPipeline::revert_binding`]
    /// 单点逆序回收，无需整激活回收。
    by_binding: HashMap<String, Vec<u64>>,
    /// 宿主级 Permanent 载体（G-10 补缺）：随宿主**常驻**、页面创建前准备的永久动作。
    /// 挂在这里的动作**不属于任何 `ActivationId`**，因此 `dispose_owner` / `revert_binding`
    /// 都不回收它们 —— 常驻语义 = "宿主本身常驻"，而非"随某次激活存活"。
    permanent: Vec<ContentAction>,
    /// 共享暂停集合（与 `HostAssembly` 的 `ui`/`resources` 同一份 `Rc`，G-09 修正）。
    /// 挂起中的激活，其激活侧动作在 [`ExtensionPipeline::resolve`] 时被隐藏。
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
    seq: u64,
}

/// 扩展解析结果：有序动作 + 冲突列表。
#[derive(Debug, Default)]
pub struct Resolved {
    pub ordered: Vec<ContentAction>,
    pub conflicts: Vec<Conflict>,
}

impl ExtensionPipeline {
    pub fn new() -> Self {
        Self::default()
    }

    /// 注入外部管理的暂停集合（由 `HostAssembly` 统一持有并更新，与 `ui`/`resources` 共用）。
    /// 独立使用的管线（如纯测试）不注入时，暂停过滤退化为空集（无暂停语义）。
    pub fn with_paused_owners(paused: Rc<RefCell<HashSet<ActivationId>>>) -> Self {
        Self {
            actions: Vec::new(),
            by_owner: HashMap::new(),
            by_binding: HashMap::new(),
            permanent: Vec::new(),
            paused_owners: paused,
            seq: 0,
        }
    }

    /// 提交一个扩展动作，并绑定到所属激活实例。
    /// 返回带全局序号（sequence）的副本；该动作此后可被 `revert_one` / `dispose_owner` 逆序回收。
    ///
    /// 生命周期纪律（防悬垂）：**声明为 [`ExtensionLifetime::Permanent`] 的动作在此直接
    /// 转投常驻载体**（[`ExtensionPipeline::submit_permanent`]），不再挂在某次激活名下 ——
    /// 否则它会被 `dispose_owner` 顺手揭掉，与"常驻"声明相矛盾（声明与行为脱节的悬垂）。
    pub fn submit(&mut self, owner: ActivationId, action: ContentAction) -> ContentAction {
        if action.lifetime == ExtensionLifetime::Permanent {
            return self.submit_permanent(action);
        }
        self.submit_owned(owner, action)
    }

    /// 逆序揭膜 `owner` 最近一次提交的动作；无可回收时返回 `None`。
    ///
    /// 健壮性（句柄丢失防御）：`revert_binding` 提前回收过的"陈旧序号"会被**跳过**
    /// 而不是让本方法 `None` 提前夭折 —— 否则 `dispose_owner` 中途退出，剩下该
    /// 属主的动作永远揭不掉。
    pub fn revert_one(&mut self, owner: ActivationId) -> Option<ContentAction> {
        loop {
            let seq = self.by_owner.get_mut(&owner)?.pop()?;
            if let Some(a) = self.remove_seq(seq) {
                return Some(a);
            }
            // 陈旧序号（已被 revert_binding 提前回收）：继续弹下一个，不夭折。
        }
    }

    /// 逆序揭膜 `owner` 本次激活提交的**全部**动作（=== 停用插件）。返回实际揭掉的条数。
    pub fn dispose_owner(&mut self, owner: ActivationId) -> usize {
        let mut out = 0;
        while self.revert_one(owner).is_some() {
            out += 1;
        }
        out
    }

    /// 带**绑定键**提交（G-03 补缺）。除 `submit` 的属主绑定外，还把动作记入 `binding`
    /// 名下的按序索引，供 [`ExtensionPipeline::revert_binding`] 按键单点回收。
    /// 适合 Temporary 动作（绑定 message/request/task/overlay 键，任务结束即回收）。
    /// 声明为 [`ExtensionLifetime::Permanent`] 的动作同样转投常驻载体（不挂属主/绑定）。
    pub fn submit_bound(
        &mut self,
        owner: ActivationId,
        binding: impl Into<String>,
        action: ContentAction,
    ) -> ContentAction {
        if action.lifetime == ExtensionLifetime::Permanent {
            return self.submit_permanent(action);
        }
        let binding = binding.into();
        let mut action = action;
        action.sequence = self.seq;
        self.seq += 1;
        self.actions.push(action.clone());
        self.by_owner.entry(owner).or_default().push(action.sequence);
        self.by_binding.entry(binding).or_default().push(action.sequence);
        action
    }

    /// 按**绑定键**逆序回收（G-03 补缺）：弹出该键名下最迟提交的动作，直到清空该键。
    /// 返回实际揭掉的条数（幂等：再调返回 0）。只影响该键，其它动作/属主不动。
    /// 同步清理 `by_owner` 里的影子序号（见 [`ExtensionPipeline::remove_seq`]）。
    pub fn revert_binding(&mut self, binding: &str) -> usize {
        let mut out = 0;
        while let Some(seq) = self.by_binding.get_mut(binding).and_then(|v| v.pop()) {
            if self.remove_seq(seq).is_some() {
                out += 1;
            }
        }
        out
    }

    /// 某绑定键名下仍存活的动作数（G-03 补缺，供诊断）。
    pub fn binding_len(&self, binding: &str) -> usize {
        self.by_binding.get(binding).map_or(0, |v| v.len())
    }

    /// 提交一条**宿主级常驻**动作（G-10 补缺）。只进 `permanent` 载体，**不挂任何 `ActivationId`
    /// 属主、不进绑定键表**：此后 `dispose_owner(任意)` / `revert_binding(任意)` 都不会收回它。
    /// 只有 [`ExtensionPipeline::clear_permanent`]（宿主整页重建/常驻载体更换）才清除。
    ///
    /// 语义一致（防悬垂）：入参的 `lifetime` 被强制为 [`ExtensionLifetime::Permanent`]，
    /// 不允许把 Temporary/SemiPermanent 动作塞进常驻载体反向"漂移"。
    pub fn submit_permanent(&mut self, mut action: ContentAction) -> ContentAction {
        action.lifetime = ExtensionLifetime::Permanent;
        action.sequence = self.seq;
        self.seq += 1;
        self.permanent.push(action.clone());
        action
    }

    /// 清空宿主级常驻载体（G-10 补缺；供宿主"页面重建/常驻重置"）。返回清掉的条数。
    pub fn clear_permanent(&mut self) -> usize {
        let n = self.permanent.len();
        self.permanent.clear();
        n
    }

    /// 宿主级常驻动作数（G-10 补缺，供诊断）。
    pub fn permanent_len(&self) -> usize {
        self.permanent.len()
    }

    /// `submit` 的实际路径：给非 Permantent 动作分配序号并入激活侧动作表与属主索引。
    fn submit_owned(&mut self, owner: ActivationId, mut action: ContentAction) -> ContentAction {
        action.sequence = self.seq;
        self.seq += 1;
        self.actions.push(action.clone());
        self.by_owner.entry(owner).or_default().push(action.sequence);
        action
    }

    /// 从激活侧动作表移除某序号的动作，并**同步清理 `by_owner` 里的影子序号**。
    ///
    /// `submit_bound` 会把同一序号同时记入 `by_owner` 与 `by_binding`；若 `revert_binding`
    /// 弹掉动作后不擦掉属主索引，后续 `dispose_owner` 会弹到陈旧序号、找不到动作而提前
    /// 夭折 —— 该属主剩下的动作**永远揭不掉**（句柄丢失）。本方法让两套索引始终一致。
    fn remove_seq(&mut self, seq: u64) -> Option<ContentAction> {
        let pos = self.actions.iter().position(|a| a.sequence == seq)?;
        let removed = self.actions.remove(pos);
        for list in self.by_owner.values_mut() {
            list.retain(|&s| s != seq);
        }
        Some(removed)
    }

    /// 解析某目标的全部**仍存活**动作（宿主级常驻动作 + 激活侧存活动作，
    /// 确定性排序：阶段 → priority → 插件 id → 提交序号），
    /// 并对互斥操作（Replace×Replace、任何 Veto 与他动作并存）产出冲突报告。
    /// 已 `revert` 的动作已不在集合内，不会被解析出来。
    ///
    /// pause 语义（G-09 修正）：**挂起中的激活，其激活侧动作在本轮解析里被隐藏**
    /// （只隐藏、不释放，`resume` 后自动恢复）；宿主级常驻动作随宿主常驻，不受暂停影响。
    pub fn resolve(&self, target: &str) -> Resolved {
        // 挂起激活的动作序号集合（借用收在块内，块结束即刻释放，不与后续排序互相拉扯）。
        let paused_seqs: HashSet<u64> = {
            let paused = self.paused_owners.borrow();
            self.by_owner
                .iter()
                .filter(|(owner, _)| paused.contains(owner))
                .flat_map(|(_, seqs)| seqs.iter().copied())
                .collect()
        };
        let mut on_target: Vec<&ContentAction> = self
            .actions
            .iter()
            .filter(|a| a.target == target && !paused_seqs.contains(&a.sequence))
            .chain(self.permanent.iter().filter(|a| a.target == target))
            .collect();

        // 确定性排序。
        on_target.sort_by_key(|a| {
            (
                a.phase.rank(),
                std::cmp::Reverse(a.priority),
                a.source_plugin.clone(),
                a.sequence,
            )
        });

        let conflicts = self.detect_conflicts(target, &on_target);
        Resolved {
            ordered: on_target.into_iter().cloned().collect(),
            conflicts,
        }
    }

    /// 冲突诊断：语义写冲突矩阵（G-12 补缺）+ 任何 Veto 并存。
    ///
    /// 判定（成对）：
    /// - 任一方为 `Veto` → 冲突（Veto 与他动作并存）；
    /// - 任一方是「独占写者」`Replace / Wrap / Transform`，且另一方不是纯监听 `Observe`
    ///   → 争用同锚点单槽，冲突（故 `Append × Replace`、`Replace × Wrap` 等此刻被诊断为冲突，
    ///     不再悬空）。
    /// - `Append / Prepend` 互为累积（不同拼接位）→ 不冲突；`Observe` 只监听不写 → 不与
    ///   独占写冲突。
    fn detect_conflicts(&self, target: &str, actions: &[&ContentAction]) -> Vec<Conflict> {
        fn is_single_write(op: Operation) -> bool {
            matches!(op, Operation::Replace | Operation::Wrap | Operation::Transform)
        }
        let mut out = Vec::new();
        for (i, a) in actions.iter().enumerate() {
            for b in actions.iter().skip(i + 1) {
                let hostile = match (a.operation, b.operation) {
                    (Operation::Veto, _) | (_, Operation::Veto) => true,
                    (la, lb) => {
                        (is_single_write(la) && lb != Operation::Observe)
                            || (is_single_write(lb) && la != Operation::Observe)
                    }
                };
                if hostile {
                    out.push(Conflict {
                        target: target.to_string(),
                        operation: a.operation,
                        left: a.source_plugin.clone(),
                        right: b.source_plugin.clone(),
                    });
                }
            }
        }
        out
    }

    /// 带 C 位协调器（Director）的解析：在诊断出的冲突后，交由 `director` 决定最终采纳的动作序列
    /// （接受/合并/否决）。缺省 [`NoDirector`] 等价于只诊断不接管。
    pub fn resolve_directed(&self, target: &str, director: &dyn Director) -> Resolved {
        let mut r = self.resolve(target);
        r.ordered = director.decide(target, r.ordered.clone(), &r.conflicts);
        r
    }

    /// 已提交的动作总数（激活侧 + 宿主级常驻，含 Off-target，供诊断）。
    pub fn len(&self) -> usize {
        self.actions.len() + self.permanent.len()
    }

    pub fn is_empty(&self) -> bool {
        self.actions.is_empty() && self.permanent.is_empty()
    }
}

/// 布局请求（立绘/侧栏/右栏等"占用一方区域"的能力接缝）。
/// 阶段 1 只声明 + 登记，冲突裁定交给 C 类布局协调器/用户（后续阶段）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LayoutRequest {
    pub target: TargetId,
    pub region: Region,
    pub preferred_size: u32,
    pub min_size: u32,
    pub max_size: u32,
    /// 属主激活实例
    pub owner: ActivationId,
    /// 提交先后序号（确定性）
    pub sequence: u64,
    /// 优先级阶梯（G-13 补缺）：同区域高优先级抢占，等优先级先到先得。默认 [`LayoutPriority::Plugin`]。
    pub priority: LayoutPriority,
}

/// 布局优先级阶梯（G-13 补缺）。裁定同区域时：`User` 最高可覆盖插件与宿主默认；
/// `Plugin` 为插件改动（同优先级按提交序先到先得）；`HostDefault` 为宿主默认策略（最低）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum LayoutPriority {
    /// 宿主默认策略（最低，易被插件/用户覆盖）
    HostDefault,
    /// 插件改动（在同优先级里先到先得）
    Plugin,
    /// 用户显式改动（最高）
    User,
}

impl Default for LayoutPriority {
    fn default() -> Self {
        LayoutPriority::Plugin
    }
}

/// 布局区域。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Region {
    Left,
    Right,
    Top,
    Bottom,
    /// 整窗底层（背景 / 立绘之下的画布）
    Underlay,
}