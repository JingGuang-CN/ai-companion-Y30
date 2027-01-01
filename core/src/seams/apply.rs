//! 操作执行器（OperationRunner，G-01 补缺）—— 把 `Operation` 的「执行语义」真正落地。
//!
//! 在此之前，`Operation::{Wrap, Transform}` 只被解析层接受并参与排序（且 G-12 已把它们视为
//! 独占写者做冲突诊断），但运行层按 `ContentNode` 本身渲染，从未作用到目标 —— 语义悬空。
//!
//! 本模块补上「应用操作」步骤（resolve 输出之后、前端渲染之前）：
//! - `Append` / `Prepend`：决定拼接位置（尾插 / 头插）；
//! - `Replace`：独占写者，替换目标；
//! - `Wrap`：用动作的 content 作为包裹模板，包裹**该锚点已被采纳的基态**（用户决策）；
//!   若该锚点无已采纳基态，如实上报 `ExecutionGap`，不产裸帧伪装成功。
//! - `Transform`：经 [`TransformRegistry`] 查找注册的转换闭包，把基态转换为 `out`；
//!   未注册则如实上报 `ExecutionGap`。
//! - `Observe`：只监听不改结果；`Veto`：拒绝当前流程（`vetoed`）。
//!
//! 与 `runtime`（把 `ContentNode` 翻译成渲染键）分层：`apply` 负责**操作语义**，
//! `runtime` 负责**节点渲染**；二者都留在 core，前端按 `Effect` 指令渲染。

use std::collections::HashMap;

use crate::seams::extend::{ContentAction, ContentNode, Operation};

/// 转换函数（G-01 Transform 执行）：把某锚点的已采纳基态转换为一段新内容。
pub type TransformFn = Box<dyn Fn(Vec<ContentNode>) -> Vec<ContentNode>>;

/// 转换器注册表（G-01 补缺）：插件/宿主在此登记 `Transform` 的转换逻辑，
/// core 按注册表执行，而不是把转换语义悬空。同名登记为替换式（可复验）。
#[derive(Default)]
pub struct TransformRegistry {
    map: HashMap<String, TransformFn>,
}

impl TransformRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    /// 登记一个转换器；同名覆盖（替换式注册）。
    pub fn register(&mut self, name: impl Into<String>, f: TransformFn) {
        self.map.insert(name.into(), f);
    }

    pub fn get(&self, name: &str) -> Option<&TransformFn> {
        self.map.get(name)
    }

    pub fn contains(&self, name: &str) -> bool {
        self.map.contains_key(name)
    }

    pub fn len(&self) -> usize {
        self.map.len()
    }

    pub fn is_empty(&self) -> bool {
        self.map.is_empty()
    }
}

/// 执行缺口：某操作有语义无法执行（G-01，非插件过错），如实上报。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExecutionGap {
    pub sequence: u64,
    pub operation: Operation,
    pub reason: String,
}

/// 一条「已执行」的效果：operation 真正作用到目标后的产物（G-01 执行语义落地）。
#[derive(Debug, Clone, PartialEq)]
pub enum Effect {
    /// 插入内容（Append 尾插 / Prepend 头插 / Replace 替换）。Replace 为独占写者，
    /// 一经出现即替换；其余 Append/Prepend 累积、定位已定。
    Insert(ContentNode),
    /// 包裹基态：`wrapper` 包裹该锚点已采纳基态（Wrap 执行）。
    Wrap {
        base: Vec<ContentNode>,
        wrapper: ContentNode,
    },
    /// 转换基态：经注册转换器把基态转为 `out`（Transform 执行）。
    Transform {
        transform: String,
        out: Vec<ContentNode>,
    },
}

/// 一次 apply 的产物：执行效果 + 执行缺口 + 是否被 Veto 拒绝。
#[derive(Debug, Clone, PartialEq)]
pub struct AppliedTarget {
    pub effects: Vec<Effect>,
    pub gaps: Vec<ExecutionGap>,
    /// 若任意动作是 `Veto`，则该锚点流程被拒绝（内容为空、前端应停止）。
    pub vetoed: bool,
}

/// 从动作内容里取 `Transform` 的转换器键（约定：`Custom{name}` 取 name，`DataView` 取载荷）。
fn transform_key(node: &ContentNode) -> String {
    match node {
        ContentNode::Custom { name, .. } => name.clone(),
        ContentNode::DataView(s) => s.clone(),
        other => format!("{other:?}"),
    }
}

/// 操作执行器：把某锚点「已交给 Director 采纳后的有序动作」应用到「已采纳基态」上，
/// 产出 `Operation` 真正作用到目标的结果；表达不了的如实上报 `ExecutionGap`（不 panic、不静默）。
#[derive(Default)]
pub struct OperationRunner {
    transforms: TransformRegistry,
}

impl OperationRunner {
    pub fn new(transforms: TransformRegistry) -> Self {
        Self { transforms }
    }

    pub fn transforms(&mut self) -> &mut TransformRegistry {
        &mut self.transforms
    }

    /// `base` = 该目标锚点已被采纳的基态内容（宿主提供）；`actions` = resolve 后、Director
    /// 采纳前的有序动作（本层按操作语义执行，冲突处置仍归 Director）。
    pub fn apply(&self, base: &[ContentNode], actions: &[ContentAction]) -> AppliedTarget {
        let mut effects: Vec<Effect> = Vec::new();
        let mut gaps: Vec<ExecutionGap> = Vec::new();
        let mut inserts: Vec<ContentNode> = Vec::new();
        let mut vetoed = false;
        let mut veto_at: Option<usize> = None; // 记录 Veto 在 actions 中的位置

        for (i, a) in actions.iter().enumerate() {
            match a.operation {
                Operation::Append => inserts.push(a.content.clone()),
                Operation::Prepend => inserts.insert(0, a.content.clone()),
                Operation::Replace => effects.push(Effect::Insert(a.content.clone())),
                Operation::Wrap => {
                    if base.is_empty() {
                        gaps.push(ExecutionGap {
                            sequence: a.sequence,
                            operation: Operation::Wrap,
                            reason: format!("锚点 `{}` 无已采纳基态可包裹", a.target),
                        });
                    } else {
                        effects.push(Effect::Wrap {
                            base: base.to_vec(),
                            wrapper: a.content.clone(),
                        });
                    }
                }
                Operation::Transform => {
                    let key = transform_key(&a.content);
                    match self.transforms.get(&key) {
                        Some(f) => {
                            let out = f(base.to_vec());
                            effects.push(Effect::Transform { transform: key, out });
                        }
                        None => gaps.push(ExecutionGap {
                            sequence: a.sequence,
                            operation: Operation::Transform,
                            reason: format!("未注册转换器 `{key}`，无法转换基态"),
                        }),
                    }
                }
                Operation::Observe => { /* 只监听，不改结果 */ }
                Operation::Veto => {
                    if veto_at.is_none() {
                        veto_at = Some(i);
                    }
                    vetoed = true;
                }
            }
        }

        // 定位落定：`Replace` 为独占写者，出现即替换（不再并入 Append/Prepend 序列）；
        // 否则 Append/Prepend（含各自定位）按序追加到已被采纳基态之后。
        let has_replace = effects.iter().any(|e| matches!(e, Effect::Insert(_)));
        if !has_replace {
            for ins in inserts {
                effects.push(Effect::Insert(ins));
            }
        }

        // Veto 后清空所有 effects 和 gaps：被拒绝的流程不产任何效果，
        // 前端据此决定是否渲染（vetoed=true → 停渲染）。
        if vetoed {
            effects.clear();
            gaps.clear();
        }

        AppliedTarget {
            effects,
            gaps,
            vetoed,
        }
    }
}