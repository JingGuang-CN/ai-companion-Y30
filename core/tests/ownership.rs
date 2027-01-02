use yoruprism_core::seams::activation::PluginActivation;
use yoruprism_core::seams::identity::{ActivationId, RegistrationKind};
use yoruprism_core::seams::registry::{RegisterError, Registry};

#[test]
fn registry_register_and_unregister() {
    let mut registry = Registry::new();
    let owner = ActivationId(1);

    let handle = registry
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();
    assert_eq!(handle.owner, owner);
    assert_eq!(handle.kind, RegistrationKind::Service);
    assert_eq!(handle.target, "core.store");
    assert!(registry.contains(&RegistrationKind::Service, "core.store"));

    assert!(registry.unregister(&handle));
    assert!(!registry.contains(&RegistrationKind::Service, "core.store"));
}

#[test]
fn registry_duplicate_rejected() {
    let mut registry = Registry::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    registry
        .register(owner_a, RegistrationKind::Service, "core.store")
        .unwrap();

    let error = registry
        .register(owner_b, RegistrationKind::Service, "core.store")
        .unwrap_err();
    match error {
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
    let mut registry = Registry::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    let handle_a = registry
        .register(owner_a, RegistrationKind::Service, "core.store")
        .unwrap();

    let mut fake_handle = handle_a.clone();
    fake_handle.owner = owner_b;
    assert!(!registry.unregister(&fake_handle));

    assert!(registry.contains(&RegistrationKind::Service, "core.store"));
}

#[test]
fn registry_generation_isolation() {
    let mut registry = Registry::new();
    let owner = ActivationId(1);

    let handle_v1 = registry
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();
    let gen_v1 = handle_v1.generation;

    registry.unregister(&handle_v1);

    let handle_v2 = registry
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();
    let gen_v2 = handle_v2.generation;

    assert_ne!(gen_v1, gen_v2);

    assert!(!registry.unregister(&handle_v1));

    assert!(registry.unregister(&handle_v2));
}

#[test]
fn registry_idempotent_unregister() {
    let mut registry = Registry::new();
    let owner = ActivationId(1);

    let handle = registry
        .register(owner, RegistrationKind::Service, "core.store")
        .unwrap();

    assert!(registry.unregister(&handle));

    assert!(!registry.unregister(&handle));
}

#[test]
fn registry_keys_sorted_deterministic() {
    let mut registry = Registry::new();
    let owner = ActivationId(1);

    registry
        .register(owner, RegistrationKind::Service, "b.service")
        .unwrap();
    registry
        .register(owner, RegistrationKind::Event, "a.event")
        .unwrap();
    registry
        .register(owner, RegistrationKind::UiEntry, "c.entry")
        .unwrap();

    let keys1 = registry.keys_sorted();
    let keys2 = registry.keys_sorted();

    assert_eq!(keys1, keys2);

    assert!(keys1.windows(2).all(|w| w[0] <= w[1]));
}

#[test]
fn activation_register_and_dispose() {
    let mut registry = Registry::new();
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    activation
        .register(&mut registry, RegistrationKind::Service, "svc1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::Event, "evt1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::UiEntry, "ui1")
        .unwrap();

    assert_eq!(activation.handle_count(), 3);
    assert_eq!(registry.len(), 3);

    let released = activation.dispose(&mut registry);
    assert_eq!(released, 3);
    assert_eq!(activation.handle_count(), 0);
    assert_eq!(registry.len(), 0);
}

#[test]
fn activation_dispose_idempotent() {
    let mut registry = Registry::new();
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    activation
        .register(&mut registry, RegistrationKind::Service, "svc1")
        .unwrap();

    let released1 = activation.dispose(&mut registry);
    assert_eq!(released1, 1);

    let released2 = activation.dispose(&mut registry);
    assert_eq!(released2, 0);
}

#[test]
fn activation_partial_failure_rollback() {
    let mut registry = Registry::new();
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    let other_owner = ActivationId(99);
    registry
        .register(other_owner, RegistrationKind::Service, "svc1")
        .unwrap();

    assert!(activation
        .register(&mut registry, RegistrationKind::Service, "svc1")
        .is_err());
    activation
        .register(&mut registry, RegistrationKind::Event, "evt1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::UiEntry, "ui1")
        .unwrap();

    let released = activation.dispose(&mut registry);
    assert_eq!(released, 2);

    assert!(registry.contains(&RegistrationKind::Service, "svc1"));
}

#[test]
fn activation_pause_resume() {
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    assert!(!activation.is_paused());

    activation.pause();
    assert!(activation.is_paused());

    activation.resume();
    assert!(!activation.is_paused());
}

#[test]
fn activation_mark_failed() {
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    assert!(!activation.is_failed());

    activation.mark_failed();
    assert!(activation.is_failed());
}

#[test]
fn activation_dispose_detailed_classification() {
    let mut registry = Registry::new();
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    activation
        .register(&mut registry, RegistrationKind::UiEntry, "ui1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::Overlay, "ov1")
        .unwrap();

    activation
        .register(&mut registry, RegistrationKind::Service, "svc1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::Event, "evt1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::Prompts, "prm1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::Parser, "prs1")
        .unwrap();

    activation
        .register(&mut registry, RegistrationKind::Task, "tsk1")
        .unwrap();
    activation
        .register(&mut registry, RegistrationKind::Sidecar, "sc1")
        .unwrap();

    let disposed = activation.dispose_detailed(&mut registry);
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
