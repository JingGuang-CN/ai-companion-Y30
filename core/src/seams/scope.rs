//! Tracks reversible injection scopes for plugin activations.

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ScopeKind {
    Service,
    Config,
    Resource,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ScopedRef {
    pub kind: ScopeKind,
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone, Default)]
pub struct Scope {
    provided: Vec<ScopedRef>,
}

impl Scope {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn provide(&mut self, kind: ScopeKind, name: impl Into<String>, value: impl Into<String>) {
        let name = name.into();
        self.provided
            .retain(|entry| entry.kind != kind || entry.name != name);
        self.provided.push(ScopedRef {
            kind,
            name,
            value: value.into(),
        });
    }

    pub fn get(&self, kind: ScopeKind, name: &str) -> Option<&str> {
        self.provided
            .iter()
            .find(|entry| entry.kind == kind && entry.name == name)
            .map(|entry| entry.value.as_str())
    }

    pub fn len(&self) -> usize {
        self.provided.len()
    }

    pub fn is_empty(&self) -> bool {
        self.provided.is_empty()
    }

    pub fn clear(&mut self) {
        self.provided.clear();
    }
}
