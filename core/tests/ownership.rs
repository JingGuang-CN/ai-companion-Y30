use yoruprism_core::seams::activation::PluginActivation;
use yoruprism_core::seams::identity::{ActivationId, RegistrationKind};
use yoruprism_core::seams::registry::{RegisterError, Registry};

#[test]
fn registry_register_and_unregister() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);

    let handle = reg
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();
    assert_eq!(handle.owner, owner);
    assert_eq!(handle.kind, RegistrationKind::Service);
    assert_eq!(handle.target, "core.store");
    assert!(reg.contains(&RegistrationKind::Service, "core.store"));

    assert!(reg.unregister(&handle));
    assert!(!reg.contains(&RegistrationKind::Service, "core.store"));
}

#[test]
fn registry_duplicate_rejected() {
    let mut reg = Registry::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    reg.register(owner_a, RegistrationKind::Service, "core.store")
        .unwrap();

    let err = reg
        .register(owner_b, RegistrationKind::Service, "core.store")
        .unwrap_err();
    match err {
        RegisterError::Duplicate {
            kind,
            target,
            existing_owner,
        } => {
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

    let handle_a = reg
        .register(owner_a, RegistrationKind::Service, "core.store")
        .unwrap();

    let mut fake_handle = handle_a.clone();
    fake_handle.owner = owner_b;
    assert!(!reg.unregister(&fake_handle));

    assert!(reg.contains(&RegistrationKind::Service, "core.store"));
}

#[test]
fn registry_generation_isolation() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);

    let handle_v1 = reg
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();
    let gen_v1 = handle_v1.generation;

    reg.unregister(&handle_v1);

    let handle_v2 = reg
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();
    let gen_v2 = handle_v2.generation;

    assert_ne!(gen_v1, gen_v2);

    assert!(!reg.unregister(&handle_v1));

    assert!(reg.unregister(&handle_v2));
}

#[test]
fn registry_idempotent_unregister() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);

    let handle = reg
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();

    assert!(reg.unregister(&handle));

    assert!(!reg.unregister(&handle));
}

#[test]
fn registry_keys_sorted_deterministic() {
    let mut reg = Registry::new();
    let owner = ActivationId(1);

    reg.register(owner, RegistrationKind::Service, "b.service")
        .unwrap();
    reg.register(owner, RegistrationKind::Event, "a.event")
        .unwrap();
    reg.register(owner, RegistrationKind::UiEntry, "c.entry")
        .unwrap();

    let keys1 = reg.keys_sorted();
    let keys2 = reg.keys_sorted();

    assert_eq!(keys1, keys2);

    assert!(keys1.windows(2).all(|w| w[0] <= w[1]));
}

#[test]
fn activation_register_and_dispose() {
    let mut reg = Registry::new();
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");

    act.register(&mut reg, RegistrationKind::Service, "svc1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::Event, "evt1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::UiEntry, "ui1")
        .unwrap();

    assert_eq!(act.handle_count(), 3);
    assert_eq!(reg.len(), 3);

    let released = act.dispose(&mut reg);
    assert_eq!(released, 3);
    assert_eq!(act.handle_count(), 0);
    assert_eq!(reg.len(), 0);
}

#[test]
fn activation_dispose_idempotent() {
    let mut reg = Registry::new();
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");

    act.register(&mut reg, RegistrationKind::Service, "svc1")
        .unwrap();

    let released1 = act.dispose(&mut reg);
    assert_eq!(released1, 1);

    let released2 = act.dispose(&mut reg);
    assert_eq!(released2, 0);
}

#[test]
fn activation_partial_failure_rollback() {
    let mut reg = Registry::new();
    let mut act = PluginActivation::new(ActivationId(1), "test-plugin");

    let other_owner = ActivationId(99);
    reg.register(other_owner, RegistrationKind::Service, "svc1")
        .unwrap();

    assert!(act
        .register(&mut reg, RegistrationKind::Service, "svc1")
        .is_err());
    act.register(&mut reg, RegistrationKind::Event, "evt1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::UiEntry, "ui1")
        .unwrap();

    let released = act.dispose(&mut reg);
    assert_eq!(released, 2);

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

    act.register(&mut reg, RegistrationKind::UiEntry, "ui1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::Overlay, "ov1")
        .unwrap();

    act.register(&mut reg, RegistrationKind::Service, "svc1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::Event, "evt1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::Prompts, "prm1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::Parser, "prs1")
        .unwrap();

    act.register(&mut reg, RegistrationKind::Task, "tsk1")
        .unwrap();
    act.register(&mut reg, RegistrationKind::Sidecar, "sc1")
        .unwrap();

    let disposed = act.dispose_detailed(&mut reg);
    assert_eq!(disposed.ui, 2);
    assert_eq!(disposed.resource, 4);
    assert_eq!(disposed.other, 2);
}

#[test]
fn handle_owns_validation() {
    let handle = yoruprism_core::seams::handle::RegistrationHandle {
        owner: ActivationId(1),
        kind: RegistrationKind::Service,
        target: "core.store".into(),
        generation: 0,
    };

    assert!(handle.owns(ActivationId(1), &RegistrationKind::Service, "core.store"));

    assert!(!handle.owns(ActivationId(2), &RegistrationKind::Service, "core.store"));

    assert!(!handle.owns(ActivationId(1), &RegistrationKind::Event, "core.store"));

    assert!(!handle.owns(ActivationId(1), &RegistrationKind::Service, "other.target"));
}
