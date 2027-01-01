//! 能力变化事件总线（G-05 补缺）：提供者能力出现/消失时**主动推送**给订阅的消费者，
//! 让消费者自动从 Waiting↔Active，无需宿主反复重查能力集。
//!
//! 设计（对应 G-05 修补方向第一项"提供者注册/注销时发布能力变化事件，订阅的消费者被推送
//! 并重算状态"）：
//!
//! - 提供者侧：宿主在 `register_service` 后发布 [`ChangeKind::Added`]，
//!   在 `unmount`（净损失能力）后发布 [`Removed`] —— 一次事件，推给所有关心该能力的消费者。
//! - 消费者侧：经 [`CapabilityBus::watch`] 订阅某能力；收到推送的回调里，消费者可读取
//!   事件，并据此重算自身就绪（典型实现是调 [`crate::seams::host::HostAssembly::readiness`]）。
//! - 订阅是手牌（[`WatchToken`]），可 [`unwatch`] 精确退订 —— 揭膜口径与所有权一致：
//!   退订即不再收到推送，底层（发布方）不被触碰/改写。

use crate::seams::coordinator::Capability;

/// 能力变化的方向。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChangeKind {
    /// 提供者登记了该能力（消费者可尝试从 Waiting → Active）。
    Added,
    /// 提供者撤下该能力（消费者应从 Active → Waiting）。
    Removed,
}

/// 一次能力变化事件。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CapabilityChange {
    pub capability: Capability,
    pub kind: ChangeKind,
}

/// 观察者：收到推送时被调用。返回 `()`；总线负责遍历并发给所有订阅者。
pub type Observer = Box<dyn FnMut(&CapabilityChange)>;

/// 订阅手牌：精确退订对应的观察者。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WatchToken(pub usize);

/// 能力变化事件总线。
#[derive(Default)]
pub struct CapabilityBus {
    // capability -> 订阅者列表（token, observer）。
    subs: std::collections::HashMap<Capability, Vec<(WatchToken, Observer)>>,
    next: usize,
}

impl CapabilityBus {
    pub fn new() -> Self {
        Self::default()
    }

    /// 订阅某能力的变化。返回手牌，供 [`CapabilityBus::unwatch`] 精确退订。
    pub fn watch(&mut self, capability: Capability, observer: Observer) -> WatchToken {
        let token = WatchToken(self.next);
        self.next += 1;
        self.subs.entry(capability).or_default().push((token, observer));
        token
    }

    /// 精确退订一个订阅（幂等：不存在的 token 无副作用）。底层发布方不受影响 —— 揭膜即退订。
    pub fn unwatch(&mut self, capability: &Capability, token: WatchToken) {
        if let Some(list) = self.subs.get_mut(capability) {
            list.retain(|(t, _)| *t != token);
        }
    }

    /// 发布一次能力变化：推给所有订阅该能力的观察者。
    pub fn publish(&mut self, change: &CapabilityChange) {
        if let Some(list) = self.subs.get_mut(&change.capability) {
            for (_, obs) in list.iter_mut() {
                obs(change);
            }
        }
    }

    /// 关心的能力数量（诊断用）。
    pub fn watched_capabilities(&self) -> usize {
        self.subs.values().filter(|v| !v.is_empty()).count()
    }

    /// 某能力下的订阅者数（诊断用）。
    pub fn subscribers_of(&self, capability: &Capability) -> usize {
        self.subs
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
        let cap = Capability("core.store".into());
        let seen = Rc::new(RefCell::new(Vec::new()));
        let seen_c = Rc::clone(&seen);
        let token = bus.watch(cap.clone(), Box::new(move |e| seen_c.borrow_mut().push(e.kind)));

        bus.publish(&CapabilityChange { capability: cap.clone(), kind: ChangeKind::Added });
        assert_eq!(*seen.borrow(), vec![ChangeKind::Added]);

        bus.publish(&CapabilityChange { capability: cap.clone(), kind: ChangeKind::Removed });
        assert_eq!(*seen.borrow(), vec![ChangeKind::Added, ChangeKind::Removed]);

        // 退订后不再收到。
        bus.unwatch(&cap, token);
        bus.publish(&CapabilityChange { capability: cap, kind: ChangeKind::Added });
        assert_eq!(seen.borrow().len(), 2);
    }
}