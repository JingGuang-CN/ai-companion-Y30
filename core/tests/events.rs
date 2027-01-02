use std::cell::RefCell;
use std::rc::Rc;
use yoruprism_core::seams::coordinator::Capability;
use yoruprism_core::seams::events::{CapabilityBus, CapabilityChange, ChangeKind};

#[test]
fn bus_watch_and_publish() {
    let mut bus = CapabilityBus::new();
    let capability = Capability("core.store".into());

    let received = Rc::new(RefCell::new(Vec::new()));
    let received_clone = Rc::clone(&received);

    let token = bus.watch(
        capability.clone(),
        Box::new(move |change| {
            received_clone.borrow_mut().push(change.kind);
        }),
    );

    bus.publish(&CapabilityChange {
        capability: capability.clone(),
        kind: ChangeKind::Added,
    });

    assert_eq!(received.borrow().len(), 1);
    assert_eq!(received.borrow()[0], ChangeKind::Added);

    bus.publish(&CapabilityChange {
        capability: capability.clone(),
        kind: ChangeKind::Removed,
    });

    assert_eq!(received.borrow().len(), 2);
    assert_eq!(received.borrow()[1], ChangeKind::Removed);

    let _ = token;
}

#[test]
fn bus_unwatch() {
    let mut bus = CapabilityBus::new();
    let capability = Capability("core.store".into());

    let received = Rc::new(RefCell::new(Vec::new()));
    let received_clone = Rc::clone(&received);

    let token = bus.watch(
        capability.clone(),
        Box::new(move |change| {
            received_clone.borrow_mut().push(change.kind);
        }),
    );

    bus.publish(&CapabilityChange {
        capability: capability.clone(),
        kind: ChangeKind::Added,
    });

    assert_eq!(received.borrow().len(), 1);

    bus.unwatch(&capability, token);

    bus.publish(&CapabilityChange {
        capability: capability.clone(),
        kind: ChangeKind::Removed,
    });

    assert_eq!(received.borrow().len(), 1);
}

#[test]
fn bus_multiple_subscribers() {
    let mut bus = CapabilityBus::new();
    let capability = Capability("core.store".into());

    let received1 = Rc::new(RefCell::new(Vec::new()));
    let received1_clone = Rc::clone(&received1);

    let received2 = Rc::new(RefCell::new(Vec::new()));
    let received2_clone = Rc::clone(&received2);

    let token1 = bus.watch(
        capability.clone(),
        Box::new(move |change| {
            received1_clone.borrow_mut().push(change.kind);
        }),
    );

    let token2 = bus.watch(
        capability.clone(),
        Box::new(move |change| {
            received2_clone.borrow_mut().push(change.kind);
        }),
    );

    bus.publish(&CapabilityChange {
        capability: capability.clone(),
        kind: ChangeKind::Added,
    });

    assert_eq!(received1.borrow().len(), 1);
    assert_eq!(received2.borrow().len(), 1);

    let _ = token1;
    let _ = token2;
}

#[test]
fn bus_different_capabilities() {
    let mut bus = CapabilityBus::new();
    let capability1 = Capability("core.store".into());
    let capability2 = Capability("tts.engine".into());

    let received1 = Rc::new(RefCell::new(Vec::new()));
    let received1_clone = Rc::clone(&received1);

    let received2 = Rc::new(RefCell::new(Vec::new()));
    let received2_clone = Rc::clone(&received2);

    let token1 = bus.watch(
        capability1.clone(),
        Box::new(move |change| {
            received1_clone.borrow_mut().push(change.kind);
        }),
    );

    let token2 = bus.watch(
        capability2.clone(),
        Box::new(move |change| {
            received2_clone.borrow_mut().push(change.kind);
        }),
    );

    bus.publish(&CapabilityChange {
        capability: capability1.clone(),
        kind: ChangeKind::Added,
    });

    assert_eq!(received1.borrow().len(), 1);
    assert_eq!(received2.borrow().len(), 0);

    bus.publish(&CapabilityChange {
        capability: capability2.clone(),
        kind: ChangeKind::Removed,
    });

    assert_eq!(received1.borrow().len(), 1);
    assert_eq!(received2.borrow().len(), 1);

    let _ = token1;
    let _ = token2;
}

#[test]
fn bus_unwatch_nonexistent_token() {
    let mut bus = CapabilityBus::new();
    let capability = Capability("core.store".into());

    bus.unwatch(&capability, yoruprism_core::seams::events::WatchToken(999));
}

#[test]
fn bus_watched_capabilities_count() {
    let mut bus = CapabilityBus::new();
    let capability1 = Capability("core.store".into());
    let capability2 = Capability("tts.engine".into());

    assert_eq!(bus.watched_capabilities(), 0);

    let token1 = bus.watch(capability1.clone(), Box::new(|_| {}));
    assert_eq!(bus.watched_capabilities(), 1);

    let token2 = bus.watch(capability2.clone(), Box::new(|_| {}));
    assert_eq!(bus.watched_capabilities(), 2);

    bus.unwatch(&capability1, token1);
    assert_eq!(bus.watched_capabilities(), 1);

    bus.unwatch(&capability2, token2);
    assert_eq!(bus.watched_capabilities(), 0);
}

#[test]
fn bus_subscribers_of_count() {
    let mut bus = CapabilityBus::new();
    let capability = Capability("core.store".into());

    assert_eq!(bus.subscribers_of(&capability), 0);

    let token1 = bus.watch(capability.clone(), Box::new(|_| {}));
    assert_eq!(bus.subscribers_of(&capability), 1);

    let token2 = bus.watch(capability.clone(), Box::new(|_| {}));
    assert_eq!(bus.subscribers_of(&capability), 2);

    bus.unwatch(&capability, token1);
    assert_eq!(bus.subscribers_of(&capability), 1);

    bus.unwatch(&capability, token2);
    assert_eq!(bus.subscribers_of(&capability), 0);
}
