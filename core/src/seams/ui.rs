//! Registers plugin UI entries and overlays with explicit ownership.

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use crate::seams::activation::PluginActivation;
use crate::seams::identity::{ActivationId, RegistrationKind};
use crate::seams::registry::{RegisterError, Registry, RegistryRef};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UiEntry {
    pub slot: String,
    pub order: i32,
    pub title: String,
    pub page_id: String,
    pub renderer: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Overlay {
    pub slot: String,
    pub order: i32,
    pub overlay_id: String,
    pub content: String,
}

enum UiMeta {
    Entry(UiEntry),
    Overlay(Overlay),
}

pub struct UiSlotRegistry {
    reg: RegistryRef,
    meta: Rc<RefCell<HashMap<(RegistrationKind, String), UiMeta>>>,
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
}

impl UiSlotRegistry {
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

    pub fn slots(&self) -> Vec<String> {
        vec![
            "core.chat".into(),
            "core.api".into(),
            "core.theme".into(),
            "core.prompts".into(),
            "background".into(),
            "overlay".into(),
        ]
    }

    pub fn claim_entry(
        &self,
        act: &mut PluginActivation,
        entry: UiEntry,
    ) -> Result<(), RegisterError> {
        let handle = act.register(
            &mut self.reg.borrow_mut(),
            RegistrationKind::UiEntry,
            &entry.page_id,
        )?;
        self.meta.borrow_mut().insert(
            (RegistrationKind::UiEntry, handle.target.clone()),
            UiMeta::Entry(entry),
        );
        Ok(())
    }

    pub fn claim_overlay(
        &self,
        act: &mut PluginActivation,
        overlay: Overlay,
    ) -> Result<(), RegisterError> {
        let handle = act.register(
            &mut self.reg.borrow_mut(),
            RegistrationKind::Overlay,
            &overlay.overlay_id,
        )?;
        self.meta.borrow_mut().insert(
            (RegistrationKind::Overlay, handle.target.clone()),
            UiMeta::Overlay(overlay),
        );
        Ok(())
    }

    fn collect_stale_keys(&self) -> Vec<(RegistrationKind, String)> {
        let reg = self.reg.borrow();
        let meta = self.meta.borrow();
        meta.keys()
            .filter(|key| !reg.contains(&key.0, &key.1))
            .cloned()
            .collect()
    }

    pub fn entries_in(&self, slot: &str) -> Vec<UiEntry> {
        let stale = self.collect_stale_keys();
        if !stale.is_empty() {
            self.meta.borrow_mut().retain(|key, _| !stale.contains(key));
        }
        let mut v: Vec<UiEntry> = {
            let reg = self.reg.borrow();
            let paused = self.paused_owners.borrow();
            let meta = self.meta.borrow();
            meta.iter()
                .filter_map(|(key, m)| match m {
                    UiMeta::Entry(e) if e.slot == slot && reg.contains(&key.0, &key.1) => {
                        let owner = reg.owner_of(&key.0, &key.1);
                        if owner.map_or(false, |id| paused.contains(&id)) {
                            return None;
                        }
                        Some(e.clone())
                    }
                    _ => None,
                })
                .collect()
        };
        v.sort_by(|a, b| {
            a.order
                .cmp(&b.order)
                .then_with(|| a.page_id.cmp(&b.page_id))
        });
        v
    }

    pub fn overlays_in(&self, slot: &str) -> Vec<Overlay> {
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
        let mut v: Vec<Overlay> = {
            let reg = self.reg.borrow();
            let paused = self.paused_owners.borrow();
            let meta = self.meta.borrow();
            meta.iter()
                .filter_map(|(key, m)| match m {
                    UiMeta::Overlay(o) if o.slot == slot && reg.contains(&key.0, &key.1) => {
                        let owner = reg.owner_of(&key.0, &key.1);
                        if owner.map_or(false, |id| paused.contains(&id)) {
                            return None;
                        }
                        Some(o.clone())
                    }
                    _ => None,
                })
                .collect()
        };
        v.sort_by(|a, b| {
            a.order
                .cmp(&b.order)
                .then_with(|| a.overlay_id.cmp(&b.overlay_id))
        });
        v
    }

    pub fn dispose(&self, act: &mut PluginActivation) -> usize {
        act.dispose(&mut self.reg.borrow_mut())
    }
}

impl Default for UiSlotRegistry {
    fn default() -> Self {
        Self::new(Registry::new_shared())
    }
}
