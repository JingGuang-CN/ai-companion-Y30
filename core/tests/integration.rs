use std::collections::HashSet;
use yoruprism_core::seams::coordinator::{Capability, PluginSpec};
use yoruprism_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, LayoutPriority, LayoutRequest, Operation, Phase,
    Region,
};
use yoruprism_core::seams::host::HostAssembly;
use yoruprism_core::seams::ui::UiEntry;

#[test]
fn integration_full_plugin_lifecycle() {
    let specs = vec![PluginSpec {
        id: "test-plugin".into(),
        provides: vec![Capability("test.cap".into())],
        requires: vec![],
        optional: vec![],
        after: vec![],
    }];

    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("test-plugin");

    // 1. mount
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

    let act_id = activation.id();
    host.claim_layout(
        &mut activation,
        LayoutRequest {
            target: "workspace.root".into(),
            region: Region::Left,
            preferred_size: 200,
            min_size: 100,
            max_size: 400,
            owner: act_id,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        },
    );

    assert_eq!(host.ui.entries_in("core.chat").len(), 1);
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.pipeline.len(), 1);
    assert_eq!(host.layout.len(), 1);

    // 4. unmount
    let report = host.unmount(&mut activation);

    assert_eq!(report.ui_released, 1);
    assert_eq!(report.resource_released, 1);
    assert_eq!(report.action_reverted, 1);
    assert_eq!(report.layout_released, 1);

    assert_eq!(host.ui.entries_in("core.chat").len(), 0);
    assert_eq!(host.resources.services().len(), 0);
    assert_eq!(host.pipeline.len(), 0);
    assert_eq!(host.layout.len(), 0);
}

#[test]
fn integration_multiple_plugins_coexist() {
    let specs = vec![
        PluginSpec {
            id: "plugin-a".into(),
            provides: vec![Capability("cap_a".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        },
        PluginSpec {
            id: "plugin-b".into(),
            provides: vec![Capability("cap_b".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        },
    ];

    let mut host = HostAssembly::with_specs(specs);
    let mut act_a = host.new_activation("plugin-a");
    let mut act_b = host.new_activation("plugin-b");

    host.mount(&mut act_a).unwrap();
    host.mount(&mut act_b).unwrap();

    host.add_entry(
        &mut act_a,
        UiEntry {
            slot: "core.chat".into(),
            order: 10,
            title: "Entry A".into(),
            page_id: "page.a".into(),
            renderer: None,
        },
    )
    .unwrap();

    host.register_service(&mut act_a, "service.a", "Service A")
        .unwrap();

    host.add_entry(
        &mut act_b,
        UiEntry {
            slot: "core.chat".into(),
            order: 20,
            title: "Entry B".into(),
            page_id: "page.b".into(),
            renderer: None,
        },
    )
    .unwrap();

    host.register_service(&mut act_b, "service.b", "Service B")
        .unwrap();

    assert_eq!(host.ui.entries_in("core.chat").len(), 2);
    assert_eq!(host.resources.services().len(), 2);

    host.unmount(&mut act_a);

    assert_eq!(host.ui.entries_in("core.chat").len(), 1);
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.ui.entries_in("core.chat")[0].page_id, "page.b");
}

#[test]
fn integration_dependency_linkage() {
    let specs = vec![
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
    ];

    let mut host = HostAssembly::with_specs(specs);
    let mut act_a = host.new_activation("A");
    let mut act_b = host.new_activation("B");

    host.mount(&mut act_a).unwrap();
    host.mount(&mut act_b).unwrap();

    host.register_service(&mut act_a, "cap_a", "Capability A")
        .unwrap();

    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);

    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(b_readiness.is_ready());

    host.unmount(&mut act_a);

    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);

    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(!b_readiness.is_ready());
    assert_eq!(b_readiness.missing.len(), 1);
}

#[test]
fn integration_pause_resume_visibility() {
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();
    host.register_service(&mut activation, "test.service", "Test")
        .unwrap();

    assert_eq!(host.resources.services().len(), 1);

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
fn integration_pause_hides_pipeline_actions() {
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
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

    assert_eq!(host.render("chat.message").frames.len(), 1);

    host.pause(&mut activation);
    assert!(activation.is_paused());
    assert!(host.pipeline.resolve("chat.message").ordered.is_empty());
    assert!(host.render("chat.message").frames.is_empty());

    host.resume(&mut activation);
    assert_eq!(host.render("chat.message").frames.len(), 1);

    host.pause(&mut activation);
    host.unmount(&mut activation);
    assert!(!activation.is_paused());
}

#[test]
fn integration_layout_conflict_resolution() {
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act_a = host.new_activation("plugin-a");
    let mut act_b = host.new_activation("plugin-b");

    host.mount(&mut act_a).unwrap();
    host.mount(&mut act_b).unwrap();

    let act_a_id = act_a.id();
    let act_b_id = act_b.id();

    host.claim_layout(
        &mut act_a,
        LayoutRequest {
            target: "workspace.root".into(),
            region: Region::Left,
            preferred_size: 200,
            min_size: 100,
            max_size: 400,
            owner: act_a_id,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        },
    );

    host.claim_layout(
        &mut act_b,
        LayoutRequest {
            target: "workspace.root".into(),
            region: Region::Left,
            preferred_size: 300,
            min_size: 150,
            max_size: 500,
            owner: act_b_id,
            sequence: 0,
            priority: LayoutPriority::User,
        },
    );

    let adjudication = host.layout.adjudicate();
    assert_eq!(adjudication.winners.len(), 1);
    assert_eq!(adjudication.winners[0].owner, act_b.id());

    host.unmount(&mut act_a);
    let adjudication = host.layout.adjudicate();
    assert_eq!(adjudication.winners.len(), 1);
    assert_eq!(adjudication.winners[0].owner, act_b.id());
}

#[test]
fn integration_content_pipeline_deterministic() {
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    for i in 0..5 {
        host.pipeline.submit(
            activation.id(),
            ContentAction {
                target: "chat.message".into(),
                operation: Operation::Append,
                content: ContentNode::Text(format!("content-{}", i)),
                phase: Phase::AfterRender,
                priority: (i * 10),
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: format!("plugin-{}", i),
                sequence: 0,
            },
        );
    }

    let resolved1 = host.pipeline.resolve("chat.message");

    let resolved2 = host.pipeline.resolve("chat.message");

    assert_eq!(resolved1.ordered.len(), resolved2.ordered.len());
    for (a, b) in resolved1.ordered.iter().zip(resolved2.ordered.iter()) {
        assert_eq!(a.source_plugin, b.source_plugin);
        assert_eq!(a.priority, b.priority);
        assert_eq!(a.sequence, b.sequence);
    }
}

#[test]
fn integration_permanent_vs_semipermanent() {
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    host.pipeline.submit_permanent(ContentAction {
        target: "chat.message".into(),
        operation: Operation::Append,
        content: ContentNode::Text("permanent".into()),
        phase: Phase::BeforeRender,
        priority: 0,
        lifetime: ExtensionLifetime::Permanent,
        source_plugin: "host".into(),
        sequence: 0,
    });

    host.pipeline.submit(
        activation.id(),
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Text("semipermanent".into()),
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "test-plugin".into(),
            sequence: 0,
        },
    );

    assert_eq!(host.pipeline.len(), 2);
    assert_eq!(host.pipeline.permanent_len(), 1);

    let report = host.unmount(&mut activation);
    assert_eq!(report.action_reverted, 1);
    assert_eq!(host.pipeline.permanent_len(), 1);

    let resolved = host.pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "host");
}

#[test]
fn integration_temporary_binding_cleanup() {
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("test-plugin");

    host.mount(&mut activation).unwrap();

    host.pipeline.submit_bound(
        activation.id(),
        "msg-123",
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Text("temporary".into()),
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::Temporary,
            source_plugin: "test-plugin".into(),
            sequence: 0,
        },
    );

    assert_eq!(host.pipeline.len(), 1);
    assert_eq!(host.pipeline.binding_len("msg-123"), 1);

    let released = host.pipeline.revert_binding("msg-123");
    assert_eq!(released, 1);
    assert_eq!(host.pipeline.len(), 0);
    assert_eq!(host.pipeline.binding_len("msg-123"), 0);
}

#[test]
fn integration_render_and_apply() {
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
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

    let run = host.render("chat.message");
    assert_eq!(run.frames.len(), 1);
    assert!(run.gaps.is_empty());

    let applied = host.apply("chat.message");
    assert!(!applied.vetoed);
    assert!(applied.gaps.is_empty());
    assert!(!applied.effects.is_empty());
}
