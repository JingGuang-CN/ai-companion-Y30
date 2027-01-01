//! 注册句柄：一次成功注册的"属主凭证"。
//!
//! `RegistrationHandle` 本身是一个**轻量、不可变**的值，记录"这次注册归谁、
//! 注册了什么、属于第几代"。它不持有注册表的引用（无 drop 副作用、无 Rc 环），
//! 释放统一由属主 `PluginActivation` 在逆序撤销时通过 `Registry::unregister`
//! 完成（owner 校验，只拆自己这次落的）。
//!
//! `generation`（代际号）用于区分同一条目在不同激活代的注册，从而保证
//! 释放"只拆最新那次"，避免误伤后续重注册。

use crate::seams::identity::{ActivationId, RegistrationKind};

/// 一次成功注册的属主凭证。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegistrationHandle {
    /// 属主：这一次激活实例。
    pub owner: ActivationId,
    /// 资源种类命名空间。
    pub kind: RegistrationKind,
    /// 资源目标 id（如 `echo.echo`、`overlay-demo.bg`）。
    pub target: String,
    /// 代际号：注册表递增分配，区分不同激活代的同目标注册。
    pub generation: u64,
}

impl RegistrationHandle {
    /// 该属主在**同代**是否拥有该 (kind, target)。
    pub fn owns(&self, owner: ActivationId, kind: &RegistrationKind, target: &str) -> bool {
        self.owner == owner && self.kind == *kind && self.target == target
    }
}