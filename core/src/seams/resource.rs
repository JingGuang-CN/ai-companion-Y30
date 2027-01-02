//! Registers plugin resources and exposes their capabilities.

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use crate::seams::activation::PluginActivation;
use crate::seams::coordinator::Capability;
use crate::seams::identity::{ActivationId, RegistrationKind};
use crate::seams::registry::{RegisterError, Registry, RegistryRef};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Registered {
    pub target: String,
    pub note: String,
}

struct Meta {
    note: String,
}

pub struct ResourceRegistry {
    registry: RegistryRef,
    meta: Rc<RefCell<HashMap<(RegistrationKind, String), Meta>>>,
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
}

impl ResourceRegistry {
    pub fn new(registry: RegistryRef) -> Self {
        Self {
            registry,
            meta: Rc::new(RefCell::new(HashMap::new())),
            paused_owners: Rc::new(RefCell::new(HashSet::new())),
        }
    }

    pub fn with_paused_owners(
        registry: RegistryRef,
        paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
    ) -> Self {
        Self {
            registry,
            meta: Rc::new(RefCell::new(HashMap::new())),
            paused_owners,
        }
    }

    fn claim(
        &self,
        activation: &mut PluginActivation,
        kind: RegistrationKind,
        target: &str,
        note: String,
    ) -> Result<(), RegisterError> {
        let handle = activation.register(&mut self.registry.borrow_mut(), kind, target)?;
        self.meta
            .borrow_mut()
            .insert((kind, handle.target.clone()), Meta { note });
        Ok(())
    }

    pub fn register_service(
        &self,
        activation: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(activation, RegistrationKind::Service, target, note.into())
    }

    pub fn register_prompt(
        &self,
        activation: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(activation, RegistrationKind::Prompts, target, note.into())
    }

    pub fn register_parser(
        &self,
        activation: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(activation, RegistrationKind::Parser, target, note.into())
    }

    pub fn register_event(
        &self,
        activation: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(activation, RegistrationKind::Event, target, note.into())
    }

    pub fn register_task(
        &self,
        activation: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(activation, RegistrationKind::Task, target, note.into())
    }

    pub fn dispose(&self, activation: &mut PluginActivation) -> usize {
        activation.dispose(&mut self.registry.borrow_mut())
    }

    fn live(&self, kind: RegistrationKind) -> Vec<Registered> {
        let stale: Vec<(RegistrationKind, String)> = {
            let registry = self.registry.borrow();
            let metadata = self.meta.borrow();
            metadata
                .keys()
                .filter(|key| !registry.contains(&key.0, &key.1))
                .cloned()
                .collect()
        };
        if !stale.is_empty() {
            self.meta.borrow_mut().retain(|key, _| !stale.contains(key));
        }
        let mut entries: Vec<Registered> = {
            let registry = self.registry.borrow();
            let paused = self.paused_owners.borrow();
            let metadata = self.meta.borrow();
            metadata
                .iter()
                .filter_map(|(key, entry_meta)| {
                    if key.0 != kind || !registry.contains(&key.0, &key.1) {
                        return None;
                    }
                    let owner = registry.owner_of(&key.0, &key.1);
                    if owner.is_some_and(|id| paused.contains(&id)) {
                        return None;
                    }
                    Some(Registered {
                        target: key.1.clone(),
                        note: entry_meta.note.clone(),
                    })
                })
                .collect()
        };
        entries.sort_by(|left, right| left.target.cmp(&right.target));
        entries
    }

    pub fn services(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Service)
    }

    pub fn prompts(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Prompts)
    }

    pub fn parsers(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Parser)
    }

    pub fn events(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Event)
    }

    pub fn tasks(&self) -> Vec<Registered> {
        self.live(RegistrationKind::Task)
    }

    pub fn provided_capabilities(&self) -> Vec<Capability> {
        self.services()
            .into_iter()
            .map(|service| Capability(service.target))
            .collect()
    }
}

impl Default for ResourceRegistry {
    fn default() -> Self {
        Self::new(Registry::new_shared())
    }
}
