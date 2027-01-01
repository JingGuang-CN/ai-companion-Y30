//! 能力事件总线测试：订阅、发布、退订

use std::cell::RefCell;
use std::rc::Rc;
use y30_core::seams::coordinator::Capability;
use y30_core::seams::events::{CapabilityBus, CapabilityChange, ChangeKind};

#[test]
fn bus_watch_and_publish() {
    let mut bus = CapabilityBus::new();
    let cap = Capability("core.store".into());
    
    let received = Rc::new(RefCell::new(Vec::new()));
    let received_clone = Rc::clone(&received);
    
    let token = bus.watch(cap.clone(), Box::new(move |change| {
        received_clone.borrow_mut().push(change.kind);
    }));
    
    // 发布 Added 事件
    bus.publish(&CapabilityChange {
        capability: cap.clone(),
        kind: ChangeKind::Added,
    });
    
    assert_eq!(received.borrow().len(), 1);
    assert_eq!(received.borrow()[0], ChangeKind::Added);
    
    // 发布 Removed 事件
    bus.publish(&CapabilityChange {
        capability: cap.clone(),
        kind: ChangeKind::Removed,
    });
    
    assert_eq!(received.borrow().len(), 2);
    assert_eq!(received.borrow()[1], ChangeKind::Removed);
    
    // 清理（避免未使用的变量警告）
    let _ = token;
}

#[test]
fn bus_unwatch() {
    let mut bus = CapabilityBus::new();
    let cap = Capability("core.store".into());
    
    let received = Rc::new(RefCell::new(Vec::new()));
    let received_clone = Rc::clone(&received);
    
    let token = bus.watch(cap.clone(), Box::new(move |change| {
        received_clone.borrow_mut().push(change.kind);
    }));
    
    // 发布事件
    bus.publish(&CapabilityChange {
        capability: cap.clone(),
        kind: ChangeKind::Added,
    });
    
    assert_eq!(received.borrow().len(), 1);
    
    // 退订
    bus.unwatch(&cap, token);
    
    // 再次发布事件
    bus.publish(&CapabilityChange {
        capability: cap.clone(),
        kind: ChangeKind::Removed,
    });
    
    // 不应该收到
    assert_eq!(received.borrow().len(), 1);
}

#[test]
fn bus_multiple_subscribers() {
    let mut bus = CapabilityBus::new();
    let cap = Capability("core.store".into());
    
    let received1 = Rc::new(RefCell::new(Vec::new()));
    let received1_clone = Rc::clone(&received1);
    
    let received2 = Rc::new(RefCell::new(Vec::new()));
    let received2_clone = Rc::clone(&received2);
    
    let token1 = bus.watch(cap.clone(), Box::new(move |change| {
        received1_clone.borrow_mut().push(change.kind);
    }));
    
    let token2 = bus.watch(cap.clone(), Box::new(move |change| {
        received2_clone.borrow_mut().push(change.kind);
    }));
    
    // 发布事件
    bus.publish(&CapabilityChange {
        capability: cap.clone(),
        kind: ChangeKind::Added,
    });
    
    // 两个订阅者都应该收到
    assert_eq!(received1.borrow().len(), 1);
    assert_eq!(received2.borrow().len(), 1);
    
    // 清理
    let _ = token1;
    let _ = token2;
}

#[test]
fn bus_different_capabilities() {
    let mut bus = CapabilityBus::new();
    let cap1 = Capability("core.store".into());
    let cap2 = Capability("tts.engine".into());
    
    let received1 = Rc::new(RefCell::new(Vec::new()));
    let received1_clone = Rc::clone(&received1);
    
    let received2 = Rc::new(RefCell::new(Vec::new()));
    let received2_clone = Rc::clone(&received2);
    
    let token1 = bus.watch(cap1.clone(), Box::new(move |change| {
        received1_clone.borrow_mut().push(change.kind);
    }));
    
    let token2 = bus.watch(cap2.clone(), Box::new(move |change| {
        received2_clone.borrow_mut().push(change.kind);
    }));
    
    // 发布 cap1 的事件
    bus.publish(&CapabilityChange {
        capability: cap1.clone(),
        kind: ChangeKind::Added,
    });
    
    // 只有订阅 cap1 的应该收到
    assert_eq!(received1.borrow().len(), 1);
    assert_eq!(received2.borrow().len(), 0);
    
    // 发布 cap2 的事件
    bus.publish(&CapabilityChange {
        capability: cap2.clone(),
        kind: ChangeKind::Removed,
    });
    
    // 只有订阅 cap2 的应该收到
    assert_eq!(received1.borrow().len(), 1);
    assert_eq!(received2.borrow().len(), 1);
    
    // 清理
    let _ = token1;
    let _ = token2;
}

#[test]
fn bus_unwatch_nonexistent_token() {
    let mut bus = CapabilityBus::new();
    let cap = Capability("core.store".into());
    
    // 退订一个不存在的 token，不应该 panic
    bus.unwatch(&cap, y30_core::seams::events::WatchToken(999));
}

#[test]
fn bus_watched_capabilities_count() {
    let mut bus = CapabilityBus::new();
    let cap1 = Capability("core.store".into());
    let cap2 = Capability("tts.engine".into());
    
    assert_eq!(bus.watched_capabilities(), 0);
    
    let token1 = bus.watch(cap1.clone(), Box::new(|_| {}));
    assert_eq!(bus.watched_capabilities(), 1);
    
    let token2 = bus.watch(cap2.clone(), Box::new(|_| {}));
    assert_eq!(bus.watched_capabilities(), 2);
    
    bus.unwatch(&cap1, token1);
    assert_eq!(bus.watched_capabilities(), 1);
    
    bus.unwatch(&cap2, token2);
    assert_eq!(bus.watched_capabilities(), 0);
}

#[test]
fn bus_subscribers_of_count() {
    let mut bus = CapabilityBus::new();
    let cap = Capability("core.store".into());
    
    assert_eq!(bus.subscribers_of(&cap), 0);
    
    let token1 = bus.watch(cap.clone(), Box::new(|_| {}));
    assert_eq!(bus.subscribers_of(&cap), 1);
    
    let token2 = bus.watch(cap.clone(), Box::new(|_| {}));
    assert_eq!(bus.subscribers_of(&cap), 2);
    
    bus.unwatch(&cap, token1);
    assert_eq!(bus.subscribers_of(&cap), 1);
    
    bus.unwatch(&cap, token2);
    assert_eq!(bus.subscribers_of(&cap), 0);
}
