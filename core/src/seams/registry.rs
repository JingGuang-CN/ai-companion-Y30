//! 资源注册表（Registry）。
//!
//! 以 `(RegistrationKind, target)` 为键的独占槽位。它遵循三条所有权纪律：
//! 1. **owner 校验**：`unregister` 只有属主本人能拆除，杜绝误删他人。
//! 2. **重复可诊断**：同 (kind, target) 已被他人占用时返回 `Duplicate`，不静默覆盖。
//! 3. **幂等释放**：generation 递增；卸载只对"当前代"生效，重复卸载返回 false。
//!
//! 通过 [`Registry::new_shared`] 产出 `Rc<RefCell<Registry>>` 共享引用供消费者
//! 注入（对应 DSH 的显式依赖注入入口）。阶段 0 为单线程环境，用 `Rc` 足够；
//! 若后续需跨线程，再整体换 `Arc<Mutex<...>>`（本模块接口不依赖类型细节）。

use std::cell::RefCell;
use std::collections::HashMap;
use std::rc::Rc;

use crate::seams::handle::RegistrationHandle;
use crate::seams::identity::{ActivationId, RegistrationKind};

/// 共享的注册表引用（依赖注入入口）。
pub type RegistryRef = Rc<RefCell<Registry>>;

/// 注册失败类型。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RegisterError {
    /// 同 (kind, target) 已被他人占用（重复注册，可诊断，不覆盖）。
    Duplicate {
        kind: RegistrationKind,
        target: String,
        existing_owner: ActivationId,
    },
    /// ActivationId 已在宿主记名（重复激活）—— 装配门面拒绝，不静默放行（G-08 补缺）。
    ActivationIdInUse { id: ActivationId, plugin_id: String },
}

impl std::fmt::Display for RegisterError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Duplicate { kind, target, existing_owner } => {
                write!(
                    f,
                    "注册冲突：{kind} '{target}' 已被激活实例 {existing_owner:?} 占用（不覆盖，需先卸载）"
                )
            }
            Self::ActivationIdInUse { id, plugin_id } => {
                write!(
                    f,
                    "激活冲突：ActivationId {id:?}（插件 '{plugin_id}'）已在宿主记名，拒绝重复激活（需新 id）"
                )
            }
        }
    }
}

impl std::error::Error for RegisterError {}

/// 单条槽位。
#[derive(Debug)]
struct Slot {
    owner: ActivationId,
    generation: u64,
}

/// 资源注册表。
#[derive(Debug, Default)]
pub struct Registry {
    slots: HashMap<(RegistrationKind, String), Slot>,
    next_generation: u64,
}

impl Registry {
    pub fn new() -> Self {
        Self::default()
    }

    /// 产出可共享的引用（`Rc<RefCell>`），供宿主注入给各消费者。
    pub fn new_shared() -> RegistryRef {
        Rc::new(RefCell::new(Self::new()))
    }

    /// 注册：(kind, target)。成功返回句柄；同目标被他人占用则 `Duplicate`。
    pub fn register(
        &mut self,
        owner: ActivationId,
        kind: RegistrationKind,
        target: impl Into<String>,
    ) -> Result<RegistrationHandle, RegisterError> {
        let target = target.into();
        let key = (kind, target.clone());
        if let Some(s) = self.slots.get(&key) {
            return Err(RegisterError::Duplicate {
                kind,
                target,
                existing_owner: s.owner,
            });
        }
        let generation = self.next_generation;
        self.next_generation += 1;
        self.slots.insert(key, Slot { owner, generation });
        Ok(RegistrationHandle {
            owner,
            kind,
            target,
            generation,
        })
    }

    /// 依句柄释放：只拆**属主本人 + 当前代**占用，杜绝误删他人、误拆更早代理入的
    /// 同目标注册（幂等：不命中返回 `false`）。
    pub fn unregister(&mut self, handle: &RegistrationHandle) -> bool {
        let key = (handle.kind, handle.target.clone());
        match self.slots.get(&key) {
            Some(slot) if slot.owner == handle.owner && slot.generation == handle.generation => {
                self.slots.remove(&key);
                true
            }
            _ => false,
        }
    }

    /// 是否已有该 (kind, target) 被占用。
    pub fn contains(&self, kind: &RegistrationKind, target: &str) -> bool {
        self.slots.contains_key(&(*kind, target.to_string()))
    }

    /// 该 (kind, target) 当前的属主。
    pub fn owner_of(&self, kind: &RegistrationKind, target: &str) -> Option<ActivationId> {
        self.slots.get(&(*kind, target.to_string())).map(|s| s.owner)
    }

    /// 已注册条目数。
    pub fn len(&self) -> usize {
        self.slots.len()
    }

    pub fn is_empty(&self) -> bool {
        self.slots.is_empty()
    }

    /// **确定性**键快照：忽略属主与代际号，只返回按 (kind, target) 排序的键集。
    /// 供跨宿主对比"注册了哪些资源、顺序如何"，不依赖内部计数器，保证可复验。
    pub fn keys_sorted(&self) -> Vec<(RegistrationKind, String)> {
        let mut v: Vec<(RegistrationKind, String)> =
            self.slots.keys().cloned().collect();
        v.sort();
        v
    }
}