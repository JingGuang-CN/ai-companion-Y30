//! Tracks owner-scoped registrations and rejects conflicting owners.

use std::cell::RefCell;
use std::collections::HashMap;
use std::rc::Rc;

use crate::seams::handle::RegistrationHandle;
use crate::seams::identity::{ActivationId, RegistrationKind};

pub type RegistryRef = Rc<RefCell<Registry>>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RegisterError {
    Duplicate {
        kind: RegistrationKind,
        target: String,
        existing_owner: ActivationId,
    },
    ActivationIdInUse {
        id: ActivationId,
        plugin_id: String,
    },
}

impl std::fmt::Display for RegisterError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Duplicate {
                kind,
                target,
                existing_owner,
            } => {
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

#[derive(Debug)]
struct Slot {
    owner: ActivationId,
    generation: u64,
}

#[derive(Debug, Default)]
pub struct Registry {
    slots: HashMap<(RegistrationKind, String), Slot>,
    next_generation: u64,
}

impl Registry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn new_shared() -> RegistryRef {
        Rc::new(RefCell::new(Self::new()))
    }

    pub fn register(
        &mut self,
        owner: ActivationId,
        kind: RegistrationKind,
        target: impl Into<String>,
    ) -> Result<RegistrationHandle, RegisterError> {
        let target = target.into();
        let key = (kind, target.clone());
        if let Some(slot) = self.slots.get(&key) {
            return Err(RegisterError::Duplicate {
                kind,
                target,
                existing_owner: slot.owner,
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

    pub fn contains(&self, kind: &RegistrationKind, target: &str) -> bool {
        self.slots.contains_key(&(*kind, target.to_string()))
    }

    pub fn owner_of(&self, kind: &RegistrationKind, target: &str) -> Option<ActivationId> {
        self.slots
            .get(&(*kind, target.to_string()))
            .map(|slot| slot.owner)
    }

    pub fn len(&self) -> usize {
        self.slots.len()
    }

    pub fn is_empty(&self) -> bool {
        self.slots.is_empty()
    }

    pub fn keys_sorted(&self) -> Vec<(RegistrationKind, String)> {
        let mut keys: Vec<(RegistrationKind, String)> = self.slots.keys().cloned().collect();
        keys.sort();
        keys
    }
}
