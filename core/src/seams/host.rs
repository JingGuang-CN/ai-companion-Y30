//! Composes registries and coordinates plugin mount, pause, and unmount.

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

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct UnmountReport {
    pub ui_released: usize,
    pub resource_released: usize,
    pub action_reverted: usize,
    pub layout_released: usize,
}

pub struct HostAssembly {
    reg: crate::seams::registry::RegistryRef,
    pub ui: UiSlotRegistry,
    pub resources: ResourceRegistry,
    pub pipeline: ExtensionPipeline,
    pub layout: LayoutCoordinator,
    coordinator: DependencyCoordinator,
    next_id: u64,
    used_ids: HashSet<ActivationId>,
    driver: Box<dyn ViewDriver>,
    known_anchors: Vec<&'static str>,
    operation: OperationRunner,
    anchor_base: HashMap<String, Vec<ContentNode>>,
    cap_events: CapabilityBus,
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
}

pub const DEFAULT_ANCHOR_PREFIXES: &[&str] = &[
    "app.",
    "workspace.",
    "sidebar.",
    "chat.",
    "composer.",
    "core.",
    "agent.",
    "background",
    "overlay",
    "actor-stage",
    "hud.",
];

impl HostAssembly {
    pub fn with_specs(specs: Vec<PluginSpec>) -> Self {
        let reg = Registry::new_shared();
        let paused_owners: Rc<RefCell<HashSet<ActivationId>>> =
            Rc::new(RefCell::new(HashSet::new()));
        Self {
            reg: reg.clone(),
            ui: UiSlotRegistry::with_paused_owners(reg.clone(), Rc::clone(&paused_owners)),
            resources: ResourceRegistry::with_paused_owners(reg, Rc::clone(&paused_owners)),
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

    pub fn with_driver(mut self, driver: impl ViewDriver + 'static) -> Self {
        self.driver = Box::new(driver);
        self
    }

    pub fn add_anchor(&mut self, prefix: impl Into<String>) -> &mut Self {
        let prefix = prefix.into();
        self.known_anchors.push(Box::leak(prefix.into_boxed_str()));
        self
    }

    pub fn allocate_id(&mut self) -> ActivationId {
        let id = ActivationId::next(&mut self.next_id);
        id
    }

    pub fn new_activation(&mut self, plugin_id: impl Into<String>) -> PluginActivation {
        PluginActivation::new(self.allocate_id(), plugin_id)
    }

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

    pub fn pause(&mut self, act: &mut PluginActivation) {
        act.pause();
        self.paused_owners.borrow_mut().insert(act.id());
    }

    pub fn resume(&mut self, act: &mut PluginActivation) {
        act.resume();
        self.paused_owners.borrow_mut().remove(&act.id());
    }

    pub fn dispose(&mut self, act: &mut PluginActivation) -> UnmountReport {
        let report = self.unmount(act);
        self.used_ids.remove(&act.id());
        report
    }

    pub fn inject(
        &self,
        act: &mut PluginActivation,
        kind: ScopeKind,
        name: impl Into<String>,
        value: impl Into<String>,
    ) {
        act.inject(kind, name, value);
    }

    pub fn topo_order(&self) -> Result<Vec<String>, crate::seams::coordinator::ResolveError> {
        self.coordinator.topo_order()
    }

    pub fn readiness(
        &self,
        provided: &std::collections::HashSet<crate::seams::coordinator::Capability>,
    ) -> Vec<crate::seams::coordinator::Readiness> {
        self.coordinator.readiness(provided)
    }

    pub fn provided_capabilities(&self) -> Vec<crate::seams::coordinator::Capability> {
        self.resources.provided_capabilities()
    }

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

    pub fn unmount(&mut self, act: &mut PluginActivation) -> UnmountReport {
        let before: std::collections::HashSet<Capability> =
            self.resources.provided_capabilities().into_iter().collect();
        let d = act.dispose_detailed(&mut self.reg.borrow_mut());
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

    pub fn add_entry(
        &self,
        act: &mut PluginActivation,
        entry: UiEntry,
    ) -> Result<(), crate::seams::registry::RegisterError> {
        self.ui.claim_entry(act, entry)
    }

    pub fn claim_layout(
        &mut self,
        act: &mut PluginActivation,
        request: LayoutRequest,
    ) -> LayoutRequest {
        self.layout.claim(act.id(), request)
    }

    pub fn register_transform(&mut self, name: impl Into<String>, f: TransformFn) {
        self.operation.transforms().register(name, f);
    }

    pub fn adopt(&mut self, target: impl Into<String>, content: Vec<ContentNode>) {
        self.anchor_base.insert(target.into(), content);
    }

    pub fn apply(&self, target: &str) -> AppliedTarget {
        let base: &[ContentNode] = self
            .anchor_base
            .get(target)
            .map_or(&[][..], |v| v.as_slice());
        let res = self.pipeline.resolve(target);
        self.operation.apply(base, &res.ordered)
    }

    pub fn watch_capability<F>(&mut self, capability: Capability, observer: F) -> WatchToken
    where
        F: FnMut(&CapabilityChange) + 'static,
    {
        self.cap_events.watch(capability, Box::new(observer))
    }

    pub fn unwatch_capability(&mut self, capability: &Capability, token: WatchToken) {
        self.cap_events.unwatch(capability, token);
    }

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
