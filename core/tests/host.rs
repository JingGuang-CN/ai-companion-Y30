use std::collections::HashSet;
use yoruprism_core::seams::coordinator::{Capability, PluginSpec};
use yoruprism_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, LayoutRequest, Operation, Phase,
};
use yoruprism_core::seams::host::{HostAssembly, DEFAULT_ANCHOR_PREFIXES};
use yoruprism_core::seams::identity::ActivationId;
use yoruprism_core::seams::registry::RegisterError;
use yoruprism_core::seams::ui::UiEntry;

fn specs() -> Vec<PluginSpec> {
    vec![
        PluginSpec {
            id: "A".into(),
            provides: vec![Capability("cap_a".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        },
        PluginSpec {
            id: "B".into(),
            provides: vec![],
            requires: vec![Capability("cap_a".into())],
            optional: vec![],
            after: vec![],
        },
    ]
}

#[test]
fn host_mount_and_unmount() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    host.add_entry(
        &mut activation,
        UiEntry {
            slot: "core.chat".into(),
            order: 10,
            title: "Test Entry".into(),
            page_id: "test.page".into(),
            renderer: None,
        },
    )
    .unwrap();

    host.register_service(&mut activation, "test.service", "Test service")
        .unwrap();

    let report = host.unmount(&mut activation);
    assert_eq!(report.ui_released, 1);
    assert_eq!(report.resource_released, 1);
}

#[test]
fn host_mount_duplicate_id_rejected() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation1 = host.new_activation("plugin-1");
    let id1 = activation1.id();

    host.mount(&mut activation1).unwrap();

    let mut activation2 = yoruprism_core::seams::activation::PluginActivation::new(id1, "plugin-2");
    let result = host.mount(&mut activation2);

    match result {
        Err(RegisterError::ActivationIdInUse { id, plugin_id }) => {
            assert_eq!(id, id1);
            assert_eq!(plugin_id, "plugin-2");
        }
        _ => panic!("Expected ActivationIdInUse error"),
    }
}

#[test]
fn host_mount_paused_rejected() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    activation.pause();

    let result = host.mount(&mut activation);

    match result {
        Err(RegisterError::ActivationIdInUse { .. }) => {}
        _ => panic!("Expected ActivationIdInUse error for paused activation"),
    }
}

#[test]
fn host_unmount_idempotent() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();
    host.register_service(&mut activation, "test.service", "Test")
        .unwrap();

    let report1 = host.unmount(&mut activation);
    assert_eq!(report1.resource_released, 1);

    let report2 = host.unmount(&mut activation);
    assert_eq!(report2.resource_released, 0);
}

#[test]
fn host_dispose_returns_id() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");
    let id = activation.id();

    host.mount(&mut activation).unwrap();

    let report = host.dispose(&mut activation);
    assert_eq!(report.resource_released, 0);

    let mut activation2 = yoruprism_core::seams::activation::PluginActivation::new(id, "plugin-2");
    host.mount(&mut activation2).unwrap();
}

#[test]
fn host_pause_resume() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();
    host.register_service(&mut activation, "test.service", "Test")
        .unwrap();

    host.pause(&mut activation);
    assert!(activation.is_paused());
    assert_eq!(host.resources.services().len(), 0);
    assert_eq!(host.ui.entries_in("core.chat").len(), 0);

    host.resume(&mut activation);
    assert!(!activation.is_paused());
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.ui.entries_in("core.chat").len(), 0);
}

#[test]
fn host_topo_order() {
    let host = HostAssembly::with_specs(specs());

    let order = host.topo_order().unwrap();

    let pos_a = order.iter().position(|id| id == "A").unwrap();
    let pos_b = order.iter().position(|id| id == "B").unwrap();
    assert!(pos_a < pos_b);
}

#[test]
fn host_readiness() {
    let host = HostAssembly::with_specs(specs());

    let provided = HashSet::new();
    let readiness = host.readiness(&provided);

    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(!b_readiness.is_ready());
    assert_eq!(b_readiness.missing.len(), 1);

    let mut provided = HashSet::new();
    provided.insert(Capability("cap_a".into()));
    let readiness = host.readiness(&provided);

    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(b_readiness.is_ready());
}

#[test]
fn host_provided_capabilities() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();
    host.register_service(&mut activation, "core.store", "Core store")
        .unwrap();

    let capabilities = host.provided_capabilities();
    assert!(capabilities.contains(&Capability("core.store".into())));
}

#[test]
fn host_render_unknown_anchor_gap() {
    let host = HostAssembly::with_specs(specs());

    let run = host.render("unknown.target");

    assert!(run.frames.is_empty());
    assert_eq!(run.gaps.len(), 1);
    assert_eq!(run.gaps[0].variant, "unknown-anchor");
}

#[test]
fn host_render_known_anchor() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    host.pipeline.submit(
        activation.id(),
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Text("test".into()),
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "test-plugin".into(),
            sequence: 0,
        },
    );

    let run = host.render("chat.message");

    assert!(!run.frames.is_empty());
    assert!(run.gaps.is_empty());
}

#[test]
fn host_add_anchor() {
    let mut host = HostAssembly::with_specs(specs());

    host.add_anchor("custom.");

    let run = host.render("custom.target");
    assert!(run.gaps.is_empty() || run.gaps[0].variant != "unknown-anchor");
}

#[test]
fn host_claim_layout() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    let request = LayoutRequest {
        target: "workspace.root".into(),
        region: yoruprism_core::seams::extend::Region::Left,
        preferred_size: 200,
        min_size: 100,
        max_size: 400,
        owner: ActivationId(0),
        sequence: 0,
        priority: yoruprism_core::seams::extend::LayoutPriority::Plugin,
    };

    host.claim_layout(&mut activation, request);

    assert_eq!(host.layout.len(), 1);
}

#[test]
fn host_register_transform() {
    let mut host = HostAssembly::with_specs(specs());

    host.register_transform(
        "uppercase",
        Box::new(|base| {
            base.into_iter()
                .map(|node| match node {
                    ContentNode::Text(s) => ContentNode::Text(s.to_uppercase()),
                    other => other,
                })
                .collect()
        }),
    );

    host.adopt("test.target", vec![ContentNode::Text("hello".into())]);

    let mut activation = host.new_activation("test-plugin");
    host.mount(&mut activation).unwrap();

    host.pipeline.submit(
        activation.id(),
        ContentAction {
            target: "test.target".into(),
            operation: Operation::Transform,
            content: ContentNode::Custom {
                name: "uppercase".into(),
                payload: "".into(),
            },
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "test-plugin".into(),
            sequence: 0,
        },
    );

    let applied = host.apply("test.target");
    assert!(
        applied.gaps.is_empty(),
        "Transform should be registered and execute without gap"
    );
    assert!(!applied.effects.is_empty());
}

#[test]
fn host_adopt_and_apply() {
    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    host.adopt("chat.message", vec![ContentNode::Text("original".into())]);

    host.pipeline.submit(
        activation.id(),
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Text("appended".into()),
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "test-plugin".into(),
            sequence: 0,
        },
    );

    let applied = host.apply("chat.message");

    assert!(!applied.vetoed);
    assert!(applied.gaps.is_empty());
    assert!(!applied.effects.is_empty());
}

#[test]
fn host_capability_events() {
    use std::cell::RefCell;
    use std::rc::Rc;

    let mut host = HostAssembly::with_specs(specs());
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    let seen = Rc::new(RefCell::new(Vec::new()));
    let seen_c = Rc::clone(&seen);
    let token = host.watch_capability(Capability("cap_a".into()), move |e| {
        seen_c.borrow_mut().push(e.kind);
    });

    host.register_service(&mut activation, "cap_a", "Capability A")
        .unwrap();

    assert_eq!(seen.borrow().len(), 1);
    assert_eq!(
        seen.borrow()[0],
        yoruprism_core::seams::events::ChangeKind::Added
    );

    host.unmount(&mut activation);

    assert_eq!(seen.borrow().len(), 2);
    assert_eq!(
        seen.borrow()[1],
        yoruprism_core::seams::events::ChangeKind::Removed
    );

    host.unwatch_capability(&Capability("cap_a".into()), token);
}

#[test]
fn default_anchor_prefixes() {
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"app."));
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"chat."));
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"sidebar."));
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"workspace."));
}
