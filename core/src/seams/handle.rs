//! Identifies a registration and the activation that owns it.

use crate::seams::identity::{ActivationId, RegistrationKind};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegistrationHandle {
    pub owner: ActivationId,
    pub kind: RegistrationKind,
    pub target: String,
    pub generation: u64,
}

impl RegistrationHandle {
    pub fn owns(&self, owner: ActivationId, kind: &RegistrationKind, target: &str) -> bool {
        self.owner == owner && self.kind == *kind && self.target == target
    }
}
