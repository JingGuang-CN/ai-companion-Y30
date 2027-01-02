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
    registry: RegistryRef,
    meta: Rc<RefCell<HashMap<(RegistrationKind, String), UiMeta>>>,
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
}

impl UiSlotRegistry {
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
        activation: &mut PluginActivation,
        entry: UiEntry,
    ) -> Result<(), RegisterError> {
        let handle = activation.register(
            &mut self.registry.borrow_mut(),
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
        activation: &mut PluginActivation,
        overlay: Overlay,
    ) -> Result<(), RegisterError> {
        let handle = activation.register(
            &mut self.registry.borrow_mut(),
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
        let registry = self.registry.borrow();
        let metadata = self.meta.borrow();
        metadata
            .keys()
            .filter(|key| !registry.contains(&key.0, &key.1))
            .cloned()
            .collect()
    }

    pub fn entries_in(&self, slot: &str) -> Vec<UiEntry> {
        let stale = self.collect_stale_keys();
        if !stale.is_empty() {
            self.meta.borrow_mut().retain(|key, _| !stale.contains(key));
        }
        let mut entries: Vec<UiEntry> = {
            let registry = self.registry.borrow();
            let paused = self.paused_owners.borrow();
            let metadata = self.meta.borrow();
            metadata
                .iter()
                .filter_map(|(key, entry_meta)| match entry_meta {
                    UiMeta::Entry(entry)
                        if entry.slot == slot && registry.contains(&key.0, &key.1) =>
                    {
                        let owner = registry.owner_of(&key.0, &key.1);
                        if owner.is_some_and(|id| paused.contains(&id)) {
                            return None;
                        }
                        Some(entry.clone())
                    }
                    _ => None,
                })
                .collect()
        };
        entries.sort_by(|left, right| {
            left.order
                .cmp(&right.order)
                .then_with(|| left.page_id.cmp(&right.page_id))
        });
        entries
    }

    pub fn overlays_in(&self, slot: &str) -> Vec<Overlay> {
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
        let mut overlays: Vec<Overlay> = {
            let registry = self.registry.borrow();
            let paused = self.paused_owners.borrow();
            let metadata = self.meta.borrow();
            metadata
                .iter()
                .filter_map(|(key, overlay_meta)| match overlay_meta {
                    UiMeta::Overlay(overlay)
                        if overlay.slot == slot && registry.contains(&key.0, &key.1) =>
                    {
                        let owner = registry.owner_of(&key.0, &key.1);
                        if owner.is_some_and(|id| paused.contains(&id)) {
                            return None;
                        }
                        Some(overlay.clone())
                    }
                    _ => None,
                })
                .collect()
        };
        overlays.sort_by(|left, right| {
            left.order
                .cmp(&right.order)
                .then_with(|| left.overlay_id.cmp(&right.overlay_id))
        });
        overlays
    }

    pub fn dispose(&self, activation: &mut PluginActivation) -> usize {
        activation.dispose(&mut self.registry.borrow_mut())
    }
}

impl Default for UiSlotRegistry {
    fn default() -> Self {
        Self::new(Registry::new_shared())
    }
}
