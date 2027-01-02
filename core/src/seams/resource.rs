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

    pub fn register_service(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Service, target, note.into())
    }

    pub fn register_prompt(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Prompts, target, note.into())
    }

    pub fn register_parser(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Parser, target, note.into())
    }

    pub fn register_event(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Event, target, note.into())
    }

    pub fn register_task(
        &self,
        act: &mut PluginActivation,
        target: &str,
        note: impl Into<String>,
    ) -> Result<(), RegisterError> {
        self.claim(act, RegistrationKind::Task, target, note.into())
    }

    pub fn dispose(&self, act: &mut PluginActivation) -> usize {
        act.dispose(&mut self.reg.borrow_mut())
    }

    fn live(&self, kind: RegistrationKind) -> Vec<Registered> {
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
        v.sort_by(|a, b| a.target.cmp(&b.target));
        v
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
            .map(|s| Capability(s.target))
            .collect()
    }
}

impl Default for ResourceRegistry {
    fn default() -> Self {
        Self::new(Registry::new_shared())
    }
}
