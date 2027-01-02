//! Publishes capability changes to explicitly owned subscriptions.

use crate::seams::coordinator::Capability;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChangeKind {
    Added,
    Removed,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CapabilityChange {
    pub capability: Capability,
    pub kind: ChangeKind,
}

pub type Observer = Box<dyn FnMut(&CapabilityChange)>;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WatchToken(pub usize);

#[derive(Default)]
pub struct CapabilityBus {
    subscribers: std::collections::HashMap<Capability, Vec<(WatchToken, Observer)>>,
    next_token: usize,
}

impl CapabilityBus {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn watch(&mut self, capability: Capability, observer: Observer) -> WatchToken {
        let token = WatchToken(self.next_token);
        self.next_token += 1;
        self.subscribers
            .entry(capability)
            .or_default()
            .push((token, observer));
        token
    }

    pub fn unwatch(&mut self, capability: &Capability, token: WatchToken) {
        if let Some(list) = self.subscribers.get_mut(capability) {
            list.retain(|(candidate, _)| *candidate != token);
        }
    }

    pub fn publish(&mut self, change: &CapabilityChange) {
        if let Some(list) = self.subscribers.get_mut(&change.capability) {
            for (_, observer) in list.iter_mut() {
                observer(change);
            }
        }
    }

    pub fn watched_capabilities(&self) -> usize {
        self.subscribers
            .values()
            .filter(|list| !list.is_empty())
            .count()
    }

    pub fn subscribers_of(&self, capability: &Capability) -> usize {
        self.subscribers
            .get(capability)
            .map_or(0, |list| list.len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn watch_publish_unwatch() {
        use std::cell::RefCell;
        use std::rc::Rc;
        let mut bus = CapabilityBus::new();
        let capability = Capability("core.store".into());
        let seen = Rc::new(RefCell::new(Vec::new()));
        let seen_clone = Rc::clone(&seen);
        let token = bus.watch(
            capability.clone(),
            Box::new(move |change| seen_clone.borrow_mut().push(change.kind)),
        );

        bus.publish(&CapabilityChange {
            capability: capability.clone(),
            kind: ChangeKind::Added,
        });
        assert_eq!(*seen.borrow(), vec![ChangeKind::Added]);

        bus.publish(&CapabilityChange {
            capability: capability.clone(),
            kind: ChangeKind::Removed,
        });
        assert_eq!(*seen.borrow(), vec![ChangeKind::Added, ChangeKind::Removed]);

        bus.unwatch(&capability, token);
        bus.publish(&CapabilityChange {
            capability,
            kind: ChangeKind::Added,
        });
        assert_eq!(seen.borrow().len(), 2);
    }
}
