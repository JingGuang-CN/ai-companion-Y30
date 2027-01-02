//! Owns plugin registrations and disposes them in reverse registration order.

use crate::seams::handle::RegistrationHandle;
use crate::seams::identity::{ActivationId, RegistrationKind};
use crate::seams::registry::{RegisterError, Registry};
use crate::seams::scope::{Scope, ScopeKind};

#[derive(Debug, Clone)]
pub struct PluginActivation {
    id: ActivationId,
    plugin_id: String,
    handles: Vec<RegistrationHandle>,
    scope: Scope,
    failed: bool,
    paused: bool,
}

impl PluginActivation {
    pub fn new(id: ActivationId, plugin_id: impl Into<String>) -> Self {
        Self {
            id,
            plugin_id: plugin_id.into(),
            handles: Vec::new(),
            scope: Scope::new(),
            failed: false,
            paused: false,
        }
    }

    pub fn id(&self) -> ActivationId {
        self.id
    }

    pub fn plugin_id(&self) -> &str {
        &self.plugin_id
    }

    pub fn handle_count(&self) -> usize {
        self.handles.len()
    }

    pub fn is_failed(&self) -> bool {
        self.failed
    }

    pub fn is_paused(&self) -> bool {
        self.paused
    }

    pub fn pause(&mut self) {
        self.paused = true;
    }

    pub fn resume(&mut self) {
        self.paused = false;
    }

    pub fn mark_failed(&mut self) {
        self.failed = true;
    }

    pub fn scope(&self) -> &Scope {
        &self.scope
    }

    pub fn inject(&mut self, kind: ScopeKind, name: impl Into<String>, value: impl Into<String>) {
        self.scope.provide(kind, name, value);
    }

    pub fn register(
        &mut self,
        registry: &mut Registry,
        kind: RegistrationKind,
        target: impl Into<String>,
    ) -> Result<RegistrationHandle, RegisterError> {
        let handle = registry.register(self.id, kind, target)?;
        self.handles.push(handle.clone());
        Ok(handle)
    }

    pub fn dispose(&mut self, registry: &mut Registry) -> usize {
        let mut released = 0;
        while let Some(handle) = self.handles.pop() {
            if registry.unregister(&handle) {
                released += 1;
            }
        }
        self.scope.clear();
        self.paused = false;
        released
    }

    pub fn dispose_detailed(&mut self, registry: &mut Registry) -> Disposed {
        let mut disposed = Disposed::default();
        while let Some(handle) = self.handles.pop() {
            if !registry.unregister(&handle) {
                continue;
            }
            use RegistrationKind::*;
            match handle.kind {
                UiEntry | Overlay => disposed.ui += 1,
                Service | Event | Prompts | Parser => disposed.resource += 1,
                Task | Sidecar => disposed.other += 1,
            }
        }
        self.scope.clear();
        self.paused = false;
        disposed
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Disposed {
    pub ui: usize,
    pub resource: usize,
    pub other: usize,
}
