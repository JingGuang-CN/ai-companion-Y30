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
    subs: std::collections::HashMap<Capability, Vec<(WatchToken, Observer)>>,
    next: usize,
}

impl CapabilityBus {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn watch(&mut self, capability: Capability, observer: Observer) -> WatchToken {
        let token = WatchToken(self.next);
        self.next += 1;
        self.subs
            .entry(capability)
            .or_default()
            .push((token, observer));
        token
    }

    pub fn unwatch(&mut self, capability: &Capability, token: WatchToken) {
        if let Some(list) = self.subs.get_mut(capability) {
            list.retain(|(t, _)| *t != token);
        }
    }

    pub fn publish(&mut self, change: &CapabilityChange) {
        if let Some(list) = self.subs.get_mut(&change.capability) {
            for (_, obs) in list.iter_mut() {
                obs(change);
            }
        }
    }

    pub fn watched_capabilities(&self) -> usize {
        self.subs.values().filter(|v| !v.is_empty()).count()
    }

    pub fn subscribers_of(&self, capability: &Capability) -> usize {
        self.subs.get(capability).map_or(0, |list| list.len())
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
        let cap = Capability("core.store".into());
        let seen = Rc::new(RefCell::new(Vec::new()));
        let seen_c = Rc::clone(&seen);
        let token = bus.watch(
            cap.clone(),
            Box::new(move |e| seen_c.borrow_mut().push(e.kind)),
        );

        bus.publish(&CapabilityChange {
            capability: cap.clone(),
            kind: ChangeKind::Added,
        });
        assert_eq!(*seen.borrow(), vec![ChangeKind::Added]);

        bus.publish(&CapabilityChange {
            capability: cap.clone(),
            kind: ChangeKind::Removed,
        });
        assert_eq!(*seen.borrow(), vec![ChangeKind::Added, ChangeKind::Removed]);

        bus.unwatch(&cap, token);
        bus.publish(&CapabilityChange {
            capability: cap,
            kind: ChangeKind::Added,
        });
        assert_eq!(seen.borrow().len(), 2);
    }
}
