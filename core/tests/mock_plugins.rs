use std::collections::HashSet;
use yoruprism_core::seams::activation::PluginActivation;
use yoruprism_core::seams::coordinator::{Capability, PluginSpec};
use yoruprism_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, LayoutPriority, LayoutRequest, Operation, Phase,
    Region,
};
use yoruprism_core::seams::host::HostAssembly;
use yoruprism_core::seams::ui::Overlay;

// ============================================================================
// ============================================================================

struct TtsPlugin;

impl TtsPlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "tts-plugin".into(),
            provides: vec![Capability("tts.engine".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, activation: &mut PluginActivation) {
        host.register_service(activation, "tts.engine", "Text-to-Speech engine")
            .unwrap();

        host.resources
            .register_event(
                activation,
                "chat.after_response",
                "Auto-play TTS after response",
            )
            .unwrap();

        host.pipeline.submit(
            activation.id(),
            ContentAction {
                target: "chat.message.actions".into(),
                operation: Operation::Append,
                content: ContentNode::Button {
                    label: "🔊".into(),
                    action: "tts.play".into(),
                },
                phase: Phase::AfterRender,
                priority: 10,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "tts-plugin".into(),
                sequence: 0,
            },
        );
    }
}

struct Live2DPlugin;

impl Live2DPlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "live2d-plugin".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, activation: &mut PluginActivation) {
        let act_id = activation.id();

        host.claim_layout(
            activation,
            LayoutRequest {
                target: "workspace.root".into(),
                region: Region::Left,
                preferred_size: 300,
                min_size: 200,
                max_size: 500,
                owner: act_id,
                sequence: 0,
                priority: LayoutPriority::Plugin,
            },
        );

        host.pipeline.submit(
            activation.id(),
            ContentAction {
                target: "workspace.root".into(),
                operation: Operation::Append,
                content: ContentNode::IframePanel(
                    "<!doctype html><div id='live2d-container'></div>".into(),
                ),
                phase: Phase::AfterRender,
                priority: 10,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "live2d-plugin".into(),
                sequence: 0,
            },
        );
    }
}

struct ThemePlugin;

impl ThemePlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "theme-plugin".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, activation: &mut PluginActivation) {
        host.pipeline.submit_permanent(ContentAction {
            target: "app.root".into(),
            operation: Operation::Append,
            content: ContentNode::HtmlFragment(
                "<style>:root { --bg: #1a1a2e; --fg: #eee; }</style>".into(),
            ),
            phase: Phase::BeforeRender,
            priority: 0,
            lifetime: ExtensionLifetime::Permanent,
            source_plugin: "theme-plugin".into(),
            sequence: 0,
        });

        host.ui
            .claim_overlay(
                activation,
                Overlay {
                    slot: "background".into(),
                    order: 10,
                    overlay_id: "theme.bg".into(),
                    content: "<div class='theme-bg'></div>".into(),
                },
            )
            .unwrap();
    }
}

struct MessageModifierA;

impl MessageModifierA {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "msg-modifier-a".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, activation: &mut PluginActivation) {
        host.pipeline.submit(
            activation.id(),
            ContentAction {
                target: "chat.message.assistant".into(),
                operation: Operation::Append,
                content: ContentNode::DataView("card:summary".into()),
                phase: Phase::AfterRender,
                priority: 10,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "msg-modifier-a".into(),
                sequence: 0,
            },
        );
    }
}

struct MessageModifierB;

impl MessageModifierB {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "msg-modifier-b".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, activation: &mut PluginActivation) {
        host.pipeline.submit(
            activation.id(),
            ContentAction {
                target: "chat.message.assistant".into(),
                operation: Operation::Append,
                content: ContentNode::Button {
                    label: "复制".into(),
                    action: "copy.message".into(),
                },
                phase: Phase::AfterRender,
                priority: 20,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "msg-modifier-b".into(),
                sequence: 0,
            },
        );
    }
}

struct PerformancePlugin;

impl PerformancePlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "perf-plugin".into(),
            provides: vec![Capability("strategy.cache.chat".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, activation: &mut PluginActivation) {
        host.register_service(
            activation,
            "strategy.cache.chat",
            "Chat message caching strategy",
        )
        .unwrap();
    }
}

// ============================================================================
// ============================================================================

#[test]
fn mock_tts_plugin_full_lifecycle() {
    let specs = vec![TtsPlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("tts-plugin");

    host.mount(&mut activation).unwrap();
    TtsPlugin::mount(&mut host, &mut activation);

    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.resources.events().len(), 1);
    assert_eq!(host.pipeline.len(), 1);

    let caps = host.provided_capabilities();
    assert!(caps.contains(&Capability("tts.engine".into())));

    let resolved = host.pipeline.resolve("chat.message.actions");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "tts-plugin");

    let run = host.render("chat.message.actions");
    assert_eq!(run.frames.len(), 1);
    assert!(run.gaps.is_empty());

    let report = host.unmount(&mut activation);
    assert_eq!(report.resource_released, 2); // service + event
    assert_eq!(report.action_reverted, 1);

    assert_eq!(host.resources.services().len(), 0);
    assert_eq!(host.resources.events().len(), 0);
    assert_eq!(host.pipeline.len(), 0);
}

#[test]
fn mock_live2d_plugin_layout_and_content() {
    let specs = vec![Live2DPlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("live2d-plugin");

    host.mount(&mut activation).unwrap();
    Live2DPlugin::mount(&mut host, &mut activation);

    assert_eq!(host.layout.len(), 1);
    let adjudication = host.layout.adjudicate();
    assert_eq!(adjudication.winners.len(), 1);
    assert_eq!(adjudication.winners[0].region, Region::Left);

    let resolved = host.pipeline.resolve("workspace.root");
    assert_eq!(resolved.ordered.len(), 1);

    let run = host.render("workspace.root");
    assert_eq!(run.frames.len(), 1);

    host.unmount(&mut activation);
    assert_eq!(host.layout.len(), 0);
    assert_eq!(host.pipeline.len(), 0);
}

#[test]
fn mock_theme_plugin_permanent_and_overlay() {
    let specs = vec![ThemePlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);
    let mut activation = host.new_activation("theme-plugin");

    host.mount(&mut activation).unwrap();
    ThemePlugin::mount(&mut host, &mut activation);

    assert_eq!(host.pipeline.permanent_len(), 1);

    let overlays = host.ui.overlays_in("background");
    assert_eq!(overlays.len(), 1);
    assert_eq!(overlays[0].overlay_id, "theme.bg");

    let report = host.unmount(&mut activation);
    assert_eq!(report.ui_released, 1); // overlay
    assert_eq!(host.pipeline.permanent_len(), 1);
}

#[test]
fn mock_message_modifiers_coexist() {
    let specs = vec![MessageModifierA::specs(), MessageModifierB::specs()];
    let mut host = HostAssembly::with_specs(specs);

    let mut act_a = host.new_activation("msg-modifier-a");
    let mut act_b = host.new_activation("msg-modifier-b");

    host.mount(&mut act_a).unwrap();
    host.mount(&mut act_b).unwrap();

    MessageModifierA::mount(&mut host, &mut act_a);
    MessageModifierB::mount(&mut host, &mut act_b);

    let resolved = host.pipeline.resolve("chat.message.assistant");
    assert_eq!(resolved.ordered.len(), 2);

    assert_eq!(resolved.ordered[0].source_plugin, "msg-modifier-b");
    assert_eq!(resolved.ordered[1].source_plugin, "msg-modifier-a");

    assert!(resolved.conflicts.is_empty());

    host.unmount(&mut act_a);
    let resolved = host.pipeline.resolve("chat.message.assistant");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "msg-modifier-b");
}

#[test]
fn mock_all_plugins_together() {
    let specs = vec![
        TtsPlugin::specs(),
        Live2DPlugin::specs(),
        ThemePlugin::specs(),
        MessageModifierA::specs(),
        MessageModifierB::specs(),
        PerformancePlugin::specs(),
    ];

    let mut host = HostAssembly::with_specs(specs);

    let mut tts = host.new_activation("tts-plugin");
    let mut live2d = host.new_activation("live2d-plugin");
    let mut theme = host.new_activation("theme-plugin");
    let mut mod_a = host.new_activation("msg-modifier-a");
    let mut mod_b = host.new_activation("msg-modifier-b");
    let mut perf = host.new_activation("perf-plugin");

    host.mount(&mut tts).unwrap();
    host.mount(&mut live2d).unwrap();
    host.mount(&mut theme).unwrap();
    host.mount(&mut mod_a).unwrap();
    host.mount(&mut mod_b).unwrap();
    host.mount(&mut perf).unwrap();

    TtsPlugin::mount(&mut host, &mut tts);
    Live2DPlugin::mount(&mut host, &mut live2d);
    ThemePlugin::mount(&mut host, &mut theme);
    MessageModifierA::mount(&mut host, &mut mod_a);
    MessageModifierB::mount(&mut host, &mut mod_b);
    PerformancePlugin::mount(&mut host, &mut perf);

    assert_eq!(host.resources.services().len(), 2);
    assert_eq!(host.resources.events().len(), 1);
    assert_eq!(host.ui.overlays_in("background").len(), 1);
    assert_eq!(host.layout.len(), 1);
    assert_eq!(host.pipeline.permanent_len(), 1);

    host.unmount(&mut tts);
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.pipeline.len(), 4); // live2d + mod_a + mod_b + theme_permanent

    host.unmount(&mut live2d);
    assert_eq!(host.layout.len(), 0);
    assert_eq!(host.pipeline.len(), 3);

    host.unmount(&mut theme);
    assert_eq!(host.ui.overlays_in("background").len(), 0);
    assert_eq!(host.pipeline.permanent_len(), 1);

    host.unmount(&mut mod_a);
    host.unmount(&mut mod_b);
    host.unmount(&mut perf);

    assert_eq!(host.pipeline.permanent_len(), 1);
    assert_eq!(host.resources.services().len(), 0);
}

#[test]
fn mock_layout_conflict_two_live2d() {
    let specs = vec![Live2DPlugin::specs(), Live2DPlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);

    let mut live2d_a = host.new_activation("live2d-a");
    let mut live2d_b = host.new_activation("live2d-b");

    host.mount(&mut live2d_a).unwrap();
    host.mount(&mut live2d_b).unwrap();

    let live2d_a_id = live2d_a.id();
    host.claim_layout(
        &mut live2d_a,
        LayoutRequest {
            target: "workspace.root".into(),
            region: Region::Left,
            preferred_size: 300,
            min_size: 200,
            max_size: 500,
            owner: live2d_a_id,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        },
    );

    let live2d_b_id = live2d_b.id();
    host.claim_layout(
        &mut live2d_b,
        LayoutRequest {
            target: "workspace.root".into(),
            region: Region::Left,
            preferred_size: 250,
            min_size: 150,
            max_size: 400,
            owner: live2d_b_id,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        },
    );

    let adjudication = host.layout.adjudicate();
    assert_eq!(adjudication.winners.len(), 1);
    assert_eq!(adjudication.winners[0].owner, live2d_a_id);
    assert_eq!(adjudication.yielded.len(), 1);

    host.unmount(&mut live2d_a);
    let adjudication = host.layout.adjudicate();
    assert_eq!(adjudication.winners[0].owner, live2d_b_id);
}

#[test]
fn mock_dependency_chain() {
    let specs = vec![
        PluginSpec {
            id: "core".into(),
            provides: vec![Capability("core.store".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        },
        PluginSpec {
            id: "tts-plugin".into(),
            provides: vec![Capability("tts.engine".into())],
            requires: vec![Capability("core.store".into())],
            optional: vec![],
            after: vec![],
        },
        PerformancePlugin::specs(),
    ];

    let mut host = HostAssembly::with_specs(specs);

    let mut core_activation = host.new_activation("core");
    let mut tts = host.new_activation("tts-plugin");
    let mut perf = host.new_activation("perf-plugin");

    host.mount(&mut core_activation).unwrap();
    host.mount(&mut tts).unwrap();
    host.mount(&mut perf).unwrap();

    host.register_service(&mut core_activation, "core.store", "Core store")
        .unwrap();

    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);
    let tts_readiness = readiness
        .iter()
        .find(|entry| entry.plugin_id == "tts-plugin")
        .unwrap();
    assert!(tts_readiness.is_ready());

    host.unmount(&mut core_activation);
    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);
    let tts_readiness = readiness
        .iter()
        .find(|entry| entry.plugin_id == "tts-plugin")
        .unwrap();
    assert!(!tts_readiness.is_ready());
    assert!(tts_readiness
        .missing
        .contains(&Capability("core.store".into())));
}

#[test]
fn mock_render_all_targets() {
    let specs = vec![
        TtsPlugin::specs(),
        Live2DPlugin::specs(),
        ThemePlugin::specs(),
        MessageModifierA::specs(),
        MessageModifierB::specs(),
    ];

    let mut host = HostAssembly::with_specs(specs);

    let mut tts = host.new_activation("tts-plugin");
    let mut live2d = host.new_activation("live2d-plugin");
    let mut theme = host.new_activation("theme-plugin");
    let mut mod_a = host.new_activation("msg-modifier-a");
    let mut mod_b = host.new_activation("msg-modifier-b");

    host.mount(&mut tts).unwrap();
    host.mount(&mut live2d).unwrap();
    host.mount(&mut theme).unwrap();
    host.mount(&mut mod_a).unwrap();
    host.mount(&mut mod_b).unwrap();

    TtsPlugin::mount(&mut host, &mut tts);
    Live2DPlugin::mount(&mut host, &mut live2d);
    ThemePlugin::mount(&mut host, &mut theme);
    MessageModifierA::mount(&mut host, &mut mod_a);
    MessageModifierB::mount(&mut host, &mut mod_b);

    let run1 = host.render("chat.message.actions");
    assert_eq!(run1.frames.len(), 1);
    assert!(run1.gaps.is_empty());

    let run2 = host.render("workspace.root");
    assert_eq!(run2.frames.len(), 1);
    assert!(run2.gaps.is_empty());

    let run3 = host.render("app.root");
    assert_eq!(run3.frames.len(), 1);
    assert!(run3.gaps.is_empty());

    let run4 = host.render("chat.message.assistant");
    assert_eq!(run4.frames.len(), 2); // mod_a + mod_b
    assert!(run4.gaps.is_empty());
}
