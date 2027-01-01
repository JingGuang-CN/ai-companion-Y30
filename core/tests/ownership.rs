//! 所有权三件套测试：Registry + PluginActivation + RegistrationHandle
//! 验证插件系统的核心纪律：owner 校验、幂等释放、逆序揭膜、重复诊断

use y30_core::seams::activation::PluginActivation;
use y30_core::seams::identity::{ActivationId, RegistrationKind};
use y30_core::seams::registry::{RegisterError, Registry};

#[test]
fn registry_register_and_unregister() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);
    
    // 注册成功
    let handle = reg.register(owner, RegistrationKind::Service, "core.store").unwrap();
    assert_eq!(handle.owner, owner);
    assert_eq!(handle.kind, RegistrationKind::Service);
    assert_eq!(handle.target, "core.store");
    assert!(reg.contains(&RegistrationKind::Service, "core.store"));
    
    // 注销成功（owner 匹配）
    assert!(reg.unregister(&handle));
    assert!(!reg.contains(&RegistrationKind::Service, "core.store"));
}

#[test]
fn registry_duplicate_rejected() {
    let mut reg = Registry::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);
    
    // A 注册
    reg.register(owner_a, RegistrationKind::Service, "core.store").unwrap();
    
    // B 尝试注册同 (kind, target) → Duplicate
    let err = reg.register(owner_b, RegistrationKind::Service, "core.store").unwrap_err();
    match err {
        RegisterError::Duplicate { kind, target, existing_owner } => {
            assert_eq!(kind, RegistrationKind::Service);
            assert_eq!(target, "core.store");
            assert_eq!(existing_owner, owner_a);
        }
        _ => panic!("Expected Duplicate error"),
    }
}

#[test]
fn registry_owner_validation() {
    let mut reg = Registry::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);
    
    let handle_a = reg.register(owner_a, RegistrationKind::Service, "core.store").unwrap();
    
    // B 尝试注销 A 的句柄 → 失败（owner 不匹配）
    let mut fake_handle = handle_a.clone();
    fake_handle.owner = owner_b;
    assert!(!reg.unregister(&fake_handle));
    
    // A 的句柄仍在
    assert!(reg.contains(&RegistrationKind::Service, "core.store"));
}

#[test]
fn registry_generation_isolation() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);
    
    // 第一代
    let handle_v1 = reg.register(owner, RegistrationKind::Service, "core.store").unwrap();
    let gen_v1 = handle_v1.generation;
    
    // 注销
    reg.unregister(&handle_v1);
    
    // 第二代（同 owner、同 target，但 generation 递增）
    let handle_v2 = reg.register(owner, RegistrationKind::Service, "core.store").unwrap();
    let gen_v2 = handle_v2.generation;
    
    assert_ne!(gen_v1, gen_v2);
    
    // 旧句柄不能注销新注册
    assert!(!reg.unregister(&handle_v1));
    
    // 新句柄可以注销
    assert!(reg.unregister(&handle_v2));
}

#[test]
fn registry_idempotent_unregister() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);
    
    let handle = reg.register(owner, RegistrationKind::Service, "core.store").unwrap();
    
    // 第一次注销成功
    assert!(reg.unregister(&handle));
    
    // 第二次注销失败（幂等）
    assert!(!reg.unregister(&handle));
}

#[test]
fn registry_keys_sorted_deterministic() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);
    
    reg.register(owner, RegistrationKind::Service, "b.service").unwrap();
    reg.register(owner, RegistrationKind::Event, "a.event").unwrap();
    reg.register(owner, RegistrationKind::UiEntry, "c.entry").unwrap();
    
    let keys1 = reg.keys_sorted();
    let keys2 = reg.keys_sorted();
    
    // 多次调用结果一致
    assert_eq!(keys1, keys2);
    
    // 按 (kind, target) 排序
    assert!(keys1.windows(2).all(|w| w[0] <= w[1]));
}

#[test]
fn activation_register_and_dispose() {
    let mut reg = Registry::new();
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");
    
    // 注册多个资源
    act.register(&mut reg, RegistrationKind::Service, "svc1").unwrap();
    act.register(&mut reg, RegistrationKind::Event, "evt1").unwrap();
    act.register(&mut reg, RegistrationKind::UiEntry, "ui1").unwrap();
    
    assert_eq!(act.handle_count(), 3);
    assert_eq!(reg.len(), 3);
    
    // 逆序释放
    let released = act.dispose(&mut reg);
    assert_eq!(released, 3);
    assert_eq!(act.handle_count(), 0);
    assert_eq!(reg.len(), 0);
}

#[test]
fn activation_dispose_idempotent() {
    let mut reg = Registry::new();
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");
    
    act.register(&mut reg, RegistrationKind::Service, "svc1").unwrap();
    
    // 第一次释放
    let released1 = act.dispose(&mut reg);
    assert_eq!(released1, 1);
    
    // 第二次释放（幂等）
    let released2 = act.dispose(&mut reg);
    assert_eq!(released2, 0);
}

#[test]
fn activation_partial_failure_rollback() {
    let mut reg = Registry::new();
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");
    
    // 先占用一个槽位（模拟其他插件已注册）
    let other_owner = ActivationId(99);
    reg.register(other_owner, RegistrationKind::Service, "svc1").unwrap();
    
    // 尝试注册：svc1 会失败（重复），svc2 和 svc3 会成功
    assert!(act.register(&mut reg, RegistrationKind::Service, "svc1").is_err());
    act.register(&mut reg, RegistrationKind::Event, "evt1").unwrap();
    act.register(&mut reg, RegistrationKind::UiEntry, "ui1").unwrap();
    
    // 部分失败回滚：dispose 只释放成功注册的 2 个
    let released = act.dispose(&mut reg);
    assert_eq!(released, 2);
    
    // 其他插件的注册仍在
    assert!(reg.contains(&RegistrationKind::Service, "svc1"));
}

#[test]
fn activation_pause_resume() {
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");
    
    assert!(!act.is_paused());
    
    act.pause();
    assert!(act.is_paused());
    
    act.resume();
    assert!(!act.is_paused());
}

#[test]
fn activation_mark_failed() {
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");
    
    assert!(!act.is_failed());
    
    act.mark_failed();
    assert!(act.is_failed());
}

#[test]
fn activation_dispose_detailed_classification() {
    let mut reg = Registry::new();
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");
    
    // UI 类
    act.register(&mut reg, RegistrationKind::UiEntry, "ui1").unwrap();
    act.register(&mut reg, RegistrationKind::Overlay, "ov1").unwrap();
    
    // 资源类
    act.register(&mut reg, RegistrationKind::Service, "svc1").unwrap();
    act.register(&mut reg, RegistrationKind::Event, "evt1").unwrap();
    act.register(&mut reg, RegistrationKind::Prompts, "prm1").unwrap();
    act.register(&mut reg, RegistrationKind::Parser, "prs1").unwrap();
    
    // 其他类
    act.register(&mut reg, RegistrationKind::Task, "tsk1").unwrap();
    act.register(&mut reg, RegistrationKind::Sidecar, "sc1").unwrap();
    
    let disposed = act.dispose_detailed(&mut reg);
    assert_eq!(disposed.ui, 2);
    assert_eq!(disposed.resource, 4);
    assert_eq!(disposed.other, 2);
}

#[test]
fn handle_owns_validation() {
    let handle = y30_core::seams::handle::RegistrationHandle {
        owner: ActivationId(1),
        kind: RegistrationKind::Service,
        target: "core.store".into(),
        generation: 0,
    };
    
    // 完全匹配
    assert!(handle.owns(ActivationId(1), &RegistrationKind::Service, "core.store"));
    
    // owner 不匹配
    assert!(!handle.owns(ActivationId(2), &RegistrationKind::Service, "core.store"));
    
    // kind 不匹配
    assert!(!handle.owns(ActivationId(1), &RegistrationKind::Event, "core.store"));
    
    // target 不匹配
    assert!(!handle.owns(ActivationId(1), &RegistrationKind::Service, "other.target"));
}
