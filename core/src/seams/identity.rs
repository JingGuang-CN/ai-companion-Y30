//! Defines activation identities and registration kinds.

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ActivationId(pub u64);

impl ActivationId {
    pub fn next(counter: &mut u64) -> Self {
        let id = Self(*counter);
        *counter += 1;
        id
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct PluginId(pub String);

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum RegistrationKind {
    Service,
    Event,
    UiEntry,
    Overlay,
    Prompts,
    Parser,
    Task,
    Sidecar,
}

impl RegistrationKind {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Service => "service",
            Self::Event => "event",
            Self::UiEntry => "ui.entry",
            Self::Overlay => "ui.overlay",
            Self::Prompts => "prompts",
            Self::Parser => "parser",
            Self::Task => "task",
            Self::Sidecar => "sidecar",
        }
    }
}

impl std::fmt::Display for RegistrationKind {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.as_str())
    }
}
