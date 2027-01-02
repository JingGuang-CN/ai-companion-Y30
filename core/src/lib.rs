//! Dependency-free primitives for owned plugin activation and reversible extension composition.

pub mod seams;

#[cfg(test)]
mod tests {
    use std::collections::HashSet;

    use crate::seams::activation::PluginActivation;
    use crate::seams::coordinator::{Capability, DependencyCoordinator, PluginSpec};
    use crate::seams::extend::{
        ContentAction, ContentNode, ExtensionLifetime, ExtensionPipeline, Operation, Phase,
    };
    use crate::seams::extend::{LayoutPriority, LayoutRequest, Region};
    use crate::seams::handle::RegistrationHandle;
    use crate::seams::host::{HostAssembly, UnmountReport};
    use crate::seams::identity::{ActivationId, RegistrationKind};
    use crate::seams::layout::LayoutCoordinator;
    use crate::seams::registry::{RegisterError, Registry};
    use crate::seams::resource::ResourceRegistry;
    use crate::seams::runtime::{
        builtin_coordinator, BuiltinDriver, Frame, RenderKey, RunCoordinator, ViewDriver,
    };
    use crate::seams::scope::{Scope, ScopeKind};
    use crate::seams::supervisor::{FailurePolicy, FailureSupervisor};
    use crate::seams::ui::{Overlay, UiEntry, UiSlotRegistry};

    #[test]
    fn registry_register_unregister_and_idempotent() {
        let mut registry = Registry::new();
        let a = ActivationId(1);

        let handle = registry
            .register(a, RegistrationKind::Service, "echo.echo")
            .expect("首次注册成功");
        assert_eq!(handle.owner, a);
        assert!(registry.contains(&RegistrationKind::Service, "echo.echo"));

        let b = ActivationId(2);
        let dup = registry.register(b, RegistrationKind::Service, "echo.echo");
        match dup {
            Err(RegisterError::Duplicate { existing_owner, .. }) => {
                assert_eq!(existing_owner, a);
            }
            other => panic!("期望 Duplicate，实际 {other:?}"),
        }

        let fake = RegistrationHandle {
            owner: ActivationId(2),
            kind: RegistrationKind::Service,
            target: "echo.echo".into(),
            generation: handle.generation,
        };
        assert!(!registry.unregister(&fake));
        let stale = RegistrationHandle {
            owner: a,
            kind: RegistrationKind::Service,
            target: "echo.echo".into(),
            generation: handle.generation + 1,
        };
        assert!(!registry.unregister(&stale));
        assert!(registry.unregister(&handle));
        assert!(!registry.contains(&RegistrationKind::Service, "echo.echo"));
    }

    #[test]
    fn registry_keys_sorted_is_deterministic() {
        let mut registry = Registry::new();
        let a = ActivationId(7);
        registry
            .register(a, RegistrationKind::Service, "echo.echo")
            .unwrap();
        registry
            .register(a, RegistrationKind::UiEntry, "overlay-demo.page")
            .unwrap();
        registry
            .register(a, RegistrationKind::Prompts, "agent.persona")
            .unwrap();

        let keys = registry.keys_sorted();
        for w in keys.windows(2) {
            assert!(w[0] < w[1]);
        }
        assert_eq!(registry.len(), 3);
    }

    #[test]
    fn registry_shared_injection() {
        let shared = Registry::new_shared();
        {
            let mut registry = shared.borrow_mut();
            registry
                .register(
                    ActivationId(1),
                    RegistrationKind::Event,
                    "chat.after_response",
                )
                .unwrap();
        }
        assert!(shared
            .borrow()
            .contains(&RegistrationKind::Event, "chat.after_response"));
    }

    #[test]
    fn activation_dispose_is_lifo_and_idempotent() {
        let mut registry = Registry::new();
        let mut activation = PluginActivation::new(ActivationId(1), "demo");
        activation
            .register(&mut registry, RegistrationKind::Service, "a")
            .unwrap();
        activation
            .register(&mut registry, RegistrationKind::Service, "b")
            .unwrap();
        activation
            .register(&mut registry, RegistrationKind::Service, "c")
            .unwrap();
        assert_eq!(activation.handle_count(), 3);

        let released = activation.dispose(&mut registry);
        assert_eq!(released, 3);
        assert_eq!(activation.handle_count(), 0);
        assert!(registry.is_empty());

        assert_eq!(activation.dispose(&mut registry), 0);
        assert!(registry.is_empty());
    }

    #[test]
    fn activation_owner_isolation() {
        let mut registry = Registry::new();
        let mut a = PluginActivation::new(ActivationId(1), "a");
        let mut b = PluginActivation::new(ActivationId(2), "b");
        a.register(&mut registry, RegistrationKind::Service, "a.svc")
            .unwrap();
        b.register(&mut registry, RegistrationKind::Service, "b.svc")
            .unwrap();
        b.register(&mut registry, RegistrationKind::Overlay, "b.bg")
            .unwrap();

        assert_eq!(a.dispose(&mut registry), 1);
        assert!(registry.contains(&RegistrationKind::Service, "b.svc"));
        assert!(registry.contains(&RegistrationKind::Overlay, "b.bg"));
        assert!(!registry.contains(&RegistrationKind::Service, "a.svc"));
    }

    #[test]
    fn activation_partial_failure_rollback() {
        let mut registry = Registry::new();
        let mut c = PluginActivation::new(ActivationId(9), "c");
        c.register(&mut registry, RegistrationKind::Service, "a.svc")
            .unwrap();

        let mut a = PluginActivation::new(ActivationId(1), "a");
        a.register(&mut registry, RegistrationKind::Service, "a.one")
            .unwrap();

        let err = a.register(&mut registry, RegistrationKind::Service, "a.svc");
        assert!(matches!(err, Err(RegisterError::Duplicate { .. })));

        assert_eq!(a.dispose(&mut registry), 1);
        assert!(registry.contains(&RegistrationKind::Service, "a.svc"));
        assert!(!registry.contains(&RegistrationKind::Service, "a.one"));
    }

    #[test]
    fn coordinator_topo_order() {
        let specs = vec![
            PluginSpec {
                id: "consumer".into(),
                provides: vec![],
                requires: vec![Capability("core.store".into())],
                ..Default::default()
            },
            PluginSpec {
                id: "provider".into(),
                provides: vec![Capability("core.store".into())],
                requires: vec![],
                ..Default::default()
            },
            PluginSpec {
                id: "solo".into(),
                provides: vec![],
                requires: vec![],
                ..Default::default()
            },
        ];
        let coordinator = DependencyCoordinator::new(specs);
        let order = coordinator.topo_order().expect("无环");
        let p_idx = order.iter().position(|entry| entry == "provider").unwrap();
        let c_idx = order.iter().position(|entry| entry == "consumer").unwrap();
        assert!(p_idx < c_idx);
        assert!(order.contains(&String::from("solo")));
    }

    #[test]
    fn coordinator_cycle_detection() {
        let specs = vec![
            PluginSpec {
                id: "a".into(),
                provides: vec![Capability("a.x".into())],
                requires: vec![Capability("b.y".into())],
                ..Default::default()
            },
            PluginSpec {
                id: "b".into(),
                provides: vec![Capability("b.y".into())],
                requires: vec![Capability("a.x".into())],
                ..Default::default()
            },
        ];
        let coordinator = DependencyCoordinator::new(specs);
        assert!(matches!(
            coordinator.topo_order(),
            Err(crate::seams::coordinator::ResolveError::Cycle(_))
        ));
    }

    #[test]
    fn coordinator_readiness_transition() {
        let specs = vec![
            PluginSpec {
                id: "provider".into(),
                provides: vec![Capability("core.store".into())],
                requires: vec![],
                ..Default::default()
            },
            PluginSpec {
                id: "consumer".into(),
                provides: vec![],
                requires: vec![Capability("core.store".into())],
                ..Default::default()
            },
        ];
        let coordinator = DependencyCoordinator::new(specs);

        let provided0: HashSet<Capability> = HashSet::new();
        let readiness = coordinator
            .readiness(&provided0)
            .into_iter()
            .find(|entry| entry.plugin_id == "consumer")
            .unwrap();
        assert!(
            !readiness.is_ready() && readiness.missing.contains(&Capability("core.store".into()))
        );

        let provided1: HashSet<Capability> =
            [Capability("core.store".into())].into_iter().collect();
        let readiness = coordinator
            .readiness(&provided1)
            .into_iter()
            .find(|entry| entry.plugin_id == "consumer")
            .unwrap();
        assert!(readiness.is_ready());
    }

    #[test]
    fn pipeline_resolve_is_deterministic() {
        let mut pipeline = ExtensionPipeline::new();
        let owner = ActivationId(1);
        pipeline.submit(
            owner,
            ContentAction {
                target: "chat.message.actions".into(),
                operation: Operation::Append,
                content: ContentNode::Button {
                    label: "low".into(),
                    action: "a".into(),
                },
                phase: Phase::AfterRender,
                priority: 10,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "low-plugin".into(),
                sequence: 0,
            },
        );
        pipeline.submit(
            owner,
            ContentAction {
                target: "chat.message.actions".into(),
                operation: Operation::Append,
                content: ContentNode::Button {
                    label: "high".into(),
                    action: "b".into(),
                },
                phase: Phase::BeforeRender,
                priority: 999,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "high-plugin".into(),
                sequence: 0,
            },
        );
        pipeline.submit(
            owner,
            ContentAction {
                target: "chat.message.actions".into(),
                operation: Operation::Observe,
                content: ContentNode::Text("early".into()),
                phase: Phase::BeforeRender,
                priority: 1,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "mid-plugin".into(),
                sequence: 0,
            },
        );

        let resolved = pipeline.resolve("chat.message.actions");
        let ordered = &resolved.ordered;
        assert_eq!(ordered.len(), 3);
        assert!(ordered[0].phase == Phase::BeforeRender && ordered[1].phase == Phase::BeforeRender);
        assert_eq!(ordered[2].phase, Phase::AfterRender);
        assert_eq!(ordered[0].source_plugin, "high-plugin");
        assert_eq!(ordered[1].source_plugin, "mid-plugin");
        assert!(resolved.conflicts.is_empty());
    }

    #[test]
    fn pipeline_detects_conflicts() {
        let mut pipeline = ExtensionPipeline::new();
        let owner = ActivationId(1);
        let make_action = |source: &str, op: Operation| -> ContentAction {
            ContentAction {
                target: "chat.composer.input".into(),
                operation: op,
                content: ContentNode::Text("x".into()),
                phase: Phase::BeforeRender,
                priority: 0,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: source.into(),
                sequence: 0,
            }
        };
        pipeline.submit(owner, make_action("a", Operation::Replace));
        pipeline.submit(owner, make_action("b", Operation::Replace));
        pipeline.submit(owner, make_action("c", Operation::Veto));

        let resolved = pipeline.resolve("chat.composer.input");
        assert_eq!(resolved.conflicts.len(), 3); // a↔b (Replace), a↔c (Veto), b↔c (Veto)
    }

    #[test]
    fn pipeline_revert_is_incremental_and_reversible() {
        let mut pipeline = ExtensionPipeline::new();
        let a = ActivationId(1);
        let b = ActivationId(2);
        const T: &str = "chat.message.actions";
        let make_action = |label: &str, op: Operation| -> ContentAction {
            ContentAction {
                target: T.into(),
                operation: op,
                content: ContentNode::Button {
                    label: label.into(),
                    action: label.into(),
                },
                phase: Phase::AfterRender,
                priority: 0,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: label.into(),
                sequence: 0,
            }
        };

        pipeline.submit(a, make_action("a1", Operation::Append));
        pipeline.submit(a, make_action("a2", Operation::Append));
        pipeline.submit(b, make_action("b1", Operation::Append));
        assert_eq!(pipeline.resolve(T).ordered.len(), 3);

        let popped = pipeline.revert_one(a).expect("A 应有可回收项");
        assert_eq!(popped.source_plugin, "a2");
        assert_eq!(pipeline.resolve(T).ordered.len(), 2);

        assert_eq!(pipeline.dispose_owner(a), 1);
        let resolved = pipeline.resolve(T);
        assert_eq!(resolved.ordered.len(), 1);
        assert_eq!(resolved.ordered[0].source_plugin, "b1");

        assert_eq!(pipeline.dispose_owner(b), 1);
        assert!(pipeline.resolve(T).ordered.is_empty());
    }

    #[test]
    fn scope_injection_is_reversible_membrane() {
        let mut scope = Scope::new();
        scope.provide(ScopeKind::Service, "core.store", "store://json");
        scope.provide(ScopeKind::Service, "core.store", "store://v2");
        assert_eq!(
            scope.get(ScopeKind::Service, "core.store"),
            Some("store://v2")
        );
        scope.provide(ScopeKind::Config, "agent_max_steps", "8");
        assert_eq!(scope.len(), 2);
        scope.clear();
        assert!(scope.is_empty() && scope.get(ScopeKind::Service, "core.store").is_none());

        let mut registry = Registry::new();
        let mut activation = PluginActivation::new(ActivationId(9), "scope-demo");
        activation.inject(ScopeKind::Service, "core.store", "store://json");
        activation.inject(ScopeKind::Resource, "overlay.bg", "background");
        assert_eq!(activation.scope().len(), 2);
        activation.dispose(&mut registry);
        assert!(activation.scope().is_empty());
    }

    #[test]
    fn runtime_builtin_driver_materializes_frames() {
        let mut pipeline = ExtensionPipeline::new();
        let owner = ActivationId(1);
        const T: &str = "chat.message.body";
        let activation = |node: ContentNode| ContentAction {
            target: T.into(),
            operation: Operation::Append,
            content: node,
            phase: Phase::BeforeRender,
            priority: 0,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "star-plugin".into(),
            sequence: 0,
        };
        pipeline.submit(owner, activation(ContentNode::Text("hi".into())));
        pipeline.submit(owner, activation(ContentNode::Markdown("# t".into())));
        pipeline.submit(
            owner,
            activation(ContentNode::IframePanel("<script>live()</script>".into())),
        );
        pipeline.submit(owner, activation(ContentNode::Image("bg.png".into())));
        pipeline.submit(
            owner,
            activation(ContentNode::Button {
                label: "go".into(),
                action: "ok".into(),
            }),
        );

        let run = builtin_coordinator().run(&pipeline, T);
        assert!(run.is_clean(), "内置节点应全部可表达，缺口={:?}", run.gaps);
        assert_eq!(run.frames.len(), 5);
        let panel_frames: Vec<&Frame> = run
            .frames
            .iter()
            .filter(|frame| matches!(frame.render_key, RenderKey::Panel { .. }))
            .collect();
        assert_eq!(panel_frames.len(), 1);
        assert_eq!(run.frames[1].render_key, RenderKey::Markdown("# t".into()));
    }

    #[test]
    fn runtime_reports_custom_as_gap_not_crash() {
        let mut pipeline = ExtensionPipeline::new();
        let owner = ActivationId(2);
        const T: &str = "composer.hud";
        let node = ContentNode::Custom {
            name: "particles".into(),
            payload: "rain=on".into(),
        };
        pipeline.submit(
            owner,
            ContentAction {
                target: T.into(),
                operation: Operation::Append,
                content: node,
                phase: Phase::AfterRender,
                priority: 0,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "effects".into(),
                sequence: 0,
            },
        );

        let run = builtin_coordinator().run(&pipeline, T);
        assert!(run.frames.is_empty());
        assert_eq!(run.gaps.len(), 1);
        assert_eq!(run.gaps[0].variant, "Custom:particles");
        assert!(run.gaps[0].message.contains("宿主协议缺口"));
    }

    #[test]
    fn runtime_protocol_is_open_via_new_driver() {
        struct ParticleDriver {
            inner: BuiltinDriver,
        }
        impl ViewDriver for ParticleDriver {
            fn render(&self, node: &ContentNode) -> Result<RenderKey, String> {
                if let ContentNode::Custom { name, payload } = node {
                    if name == "particles" {
                        return Ok(RenderKey::Panel {
                            document: format!("<canvas data-particles='{payload}'></canvas>"),
                        });
                    }
                }
                self.inner.render(node)
            }
        }

        let mut pipeline = ExtensionPipeline::new();
        let owner = ActivationId(3);
        const T: &str = "composer.hud";
        pipeline.submit(
            owner,
            ContentAction {
                target: T.into(),
                operation: Operation::Append,
                content: ContentNode::Custom {
                    name: "particles".into(),
                    payload: "rain=on".into(),
                },
                phase: Phase::AfterRender,
                priority: 0,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "effects".into(),
                sequence: 0,
            },
        );

        let run = RunCoordinator::new(ParticleDriver {
            inner: BuiltinDriver,
        })
        .run(&pipeline, T);
        assert!(run.is_clean());
        assert_eq!(run.frames.len(), 1);
        match &run.frames[0].render_key {
            RenderKey::Panel { document } => assert!(document.contains("data-particles")),
            other => panic!("期望可执行 Panel 帧，实际 {other:?}"),
        }
    }

    #[test]
    fn host_assembly_unmount_peels_everything_at_once() {
        let mut host = HostAssembly::with_specs(vec![PluginSpec {
            id: "a".into(),
            provides: vec![Capability("core.foo".into())],
            requires: vec![],
            ..Default::default()
        }]);
        const T: &str = "chat.message.body";
        let activation = |src: &str| ContentAction {
            target: T.into(),
            operation: Operation::Append,
            content: ContentNode::Text("x".into()),
            phase: Phase::BeforeRender,
            priority: 0,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: src.into(),
            sequence: 0,
        };

        let mut a = PluginActivation::new(ActivationId(1), "a");
        let mut b = PluginActivation::new(ActivationId(2), "b");

        host.resources
            .register_service(&mut a, "core.foo", "foo svc")
            .unwrap();
        host.add_entry(
            &mut a,
            UiEntry {
                slot: "core.chat".into(),
                order: 1,
                title: "A".into(),
                page_id: "a.page".into(),
                renderer: None,
            },
        )
        .unwrap();
        host.pipeline.submit(a.id(), activation("a"));
        host.inject(&mut a, ScopeKind::Service, "core.store", "json");
        host.add_entry(
            &mut b,
            UiEntry {
                slot: "core.chat".into(),
                order: 2,
                title: "B".into(),
                page_id: "b.page".into(),
                renderer: None,
            },
        )
        .unwrap();
        host.pipeline.submit(b.id(), activation("b"));

        let provided = host.provided_capabilities();
        assert!(provided.contains(&Capability("core.foo".into())));
        assert_eq!(host.render(T).frames.len(), 2);
        assert_eq!(host.ui.entries_in("core.chat").len(), 2);
        assert_eq!(
            a.scope().get(ScopeKind::Service, "core.store"),
            Some("json")
        );

        let report = host.unmount(&mut a);
        assert_eq!(report.ui_released, 1);
        assert_eq!(report.resource_released, 1);
        assert_eq!(report.action_reverted, 1);
        assert!(!host
            .provided_capabilities()
            .contains(&Capability("core.foo".into())));
        let entries = host.ui.entries_in("core.chat");
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].page_id, "b.page");
        let run = host.render(T);
        assert_eq!(run.frames.len(), 1);
        assert_eq!(run.frames[0].source, "b");
        assert!(a.scope().is_empty(), "作用域注入已随揭膜清空");

        let again = host.unmount(&mut a);
        assert_eq!(again, UnmountReport::default());

        let report_b = host.unmount(&mut b);
        assert_eq!(report_b.ui_released, 1);
        assert_eq!(report_b.action_reverted, 1);
        assert!(host.ui.entries_in("core.chat").is_empty());
        assert!(host.render(T).frames.is_empty());
    }

    #[test]
    fn ui_slots_reversible_on_dispose() {
        let ui = UiSlotRegistry::default();
        let mut a = PluginActivation::new(ActivationId(1), "a");
        let mut b = PluginActivation::new(ActivationId(2), "b");

        ui.claim_entry(
            &mut a,
            UiEntry {
                slot: "core.chat".into(),
                order: 1,
                title: "A 页".into(),
                page_id: "a.page".into(),
                renderer: None,
            },
        )
        .unwrap();
        ui.claim_overlay(
            &mut a,
            Overlay {
                slot: "background".into(),
                order: 0,
                overlay_id: "a.bg".into(),
                content: "<div>背景</div>".into(),
            },
        )
        .unwrap();
        ui.claim_entry(
            &mut b,
            UiEntry {
                slot: "core.chat".into(),
                order: 2,
                title: "B 页".into(),
                page_id: "b.page".into(),
                renderer: None,
            },
        )
        .unwrap();

        assert_eq!(ui.entries_in("core.chat").len(), 2);
        assert_eq!(ui.overlays_in("background").len(), 1);

        assert_eq!(ui.dispose(&mut a), 2);
        let entries = ui.entries_in("core.chat");
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].page_id, "b.page");
        assert!(ui.overlays_in("background").is_empty());
        assert_eq!(ui.dispose(&mut b), 1);
        assert!(ui.entries_in("core.chat").is_empty());
    }

    #[test]
    fn resource_seam_reversible_on_dispose() {
        let resources = ResourceRegistry::default();
        let mut a = PluginActivation::new(ActivationId(1), "a");
        let mut b = PluginActivation::new(ActivationId(2), "b");

        resources
            .register_service(&mut a, "a.svc", "A 服务")
            .unwrap();
        resources
            .register_prompt(&mut a, "a.persona", "A 人设")
            .unwrap();
        resources
            .register_event(&mut b, "chat.after_response", "b.tts.speak")
            .unwrap();
        resources
            .register_parser(&mut b, "diary", "日记解析器")
            .unwrap();

        assert_eq!(resources.services().len(), 1);
        assert_eq!(resources.prompts().len(), 1);
        assert_eq!(resources.events().len(), 1);
        assert_eq!(resources.parsers().len(), 1);

        assert_eq!(resources.dispose(&mut a), 2);
        assert!(resources.services().is_empty());
        assert!(resources.prompts().is_empty());
        assert_eq!(resources.events().len(), 1);
        assert_eq!(resources.parsers().len(), 1);

        assert_eq!(resources.dispose(&mut b), 2);
        assert!(resources.events().is_empty() && resources.parsers().is_empty());
    }

    #[test]
    fn resource_connects_to_coordinator_readiness() {
        let specs = vec![
            PluginSpec {
                id: "provider".into(),
                provides: vec![Capability("core.store".into())],
                requires: vec![],
                ..Default::default()
            },
            PluginSpec {
                id: "consumer".into(),
                provides: vec![],
                requires: vec![Capability("core.store".into())],
                ..Default::default()
            },
        ];
        let coordinator = DependencyCoordinator::new(specs);
        let resources = ResourceRegistry::default();
        let mut provider = PluginActivation::new(ActivationId(1), "provider");

        let missing0 = coordinator
            .readiness(&resources.provided_capabilities().into_iter().collect())
            .into_iter()
            .find(|entry| entry.plugin_id == "consumer")
            .unwrap()
            .missing;
        assert_eq!(missing0, vec![Capability("core.store".into())]);

        resources
            .register_service(&mut provider, "core.store", "存储")
            .unwrap();
        let readiness1 = coordinator
            .readiness(&resources.provided_capabilities().into_iter().collect())
            .into_iter()
            .find(|entry| entry.plugin_id == "consumer")
            .unwrap();
        assert!(readiness1.is_ready());

        resources.dispose(&mut provider);
        let missing1 = coordinator
            .readiness(&resources.provided_capabilities().into_iter().collect())
            .into_iter()
            .find(|entry| entry.plugin_id == "consumer")
            .unwrap()
            .missing;
        assert_eq!(missing1, vec![Capability("core.store".into())]);
    }

    #[test]
    fn layout_coordinator_adjudicates_regions_and_peels_by_owner() {
        let mut layout = LayoutCoordinator::new();
        let owner_a = ActivationId(1);
        let owner_b = ActivationId(2);
        let owner_c = ActivationId(3);
        let request = |owner, region: Region| LayoutRequest {
            target: "actor-stage".into(),
            region,
            preferred_size: 320,
            min_size: 160,
            max_size: 480,
            owner,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        };

        layout.claim(owner_a, request(owner_a, Region::Left));
        layout.claim(owner_b, request(owner_b, Region::Left));
        let _owner_c = layout.claim(owner_c, request(owner_c, Region::Underlay));
        layout.claim(owner_a, request(owner_a, Region::Left));

        let adjudication = layout.adjudicate();
        assert_eq!(adjudication.winners.len(), 2);
        let left_winner = adjudication
            .winners
            .iter()
            .find(|winner| winner.region == Region::Left)
            .unwrap();
        assert_eq!(left_winner.owner, owner_a);
        assert!(adjudication
            .winners
            .iter()
            .any(|winner| winner.region == Region::Underlay && winner.owner == owner_c));
        assert_eq!(adjudication.yielded.len(), 2);
        assert!(adjudication
            .yielded
            .iter()
            .all(|(_, winner)| winner.owner == owner_a));

        assert_eq!(layout.dispose_owner(owner_a), 2);
        let adjudication2 = layout.adjudicate();
        let left_winner2 = adjudication2
            .winners
            .iter()
            .find(|winner| winner.region == Region::Left)
            .unwrap();
        assert_eq!(left_winner2.owner, owner_b, "A 揭膜后，Left 让位给先到的 B");
        assert_eq!(layout.dispose_owner(owner_c), 1);
        assert!(layout
            .adjudicate()
            .winners
            .iter()
            .find(|winner| winner.region == Region::Underlay)
            .is_none());
        assert_eq!(layout.dispose_owner(owner_a), 0);
    }

    #[test]
    fn supervisor_handles_emergency_rollback_and_recovery() {
        let order = vec![
            "core".to_string(),
            "agent".to_string(),
            "effects".to_string(),
        ];
        let mut rollback_log: Vec<String> = Vec::new();
        let mount = |id: &str| -> Result<(), String> {
            if id == "agent" {
                Err("缺少依赖 core.x".into())
            } else {
                Ok(())
            }
        };

        let emergency_supervisor = FailureSupervisor::new(FailurePolicy::EmergencyStop);
        let outcome1 = emergency_supervisor.supervise(order.clone(), mount, |id: &str| {
            rollback_log.push(id.to_string())
        });
        assert_eq!(outcome1.attempted, 2, "急停后 effects 不再尝试");
        assert!(outcome1.stopped_early);
        assert_eq!(outcome1.succeeded, vec!["core".to_string()]);
        assert_eq!(outcome1.failed.len(), 1);
        assert!(
            !outcome1.succeeded.contains(&"effects".to_string()),
            "急停后 effects 未被尝试装配"
        );

        rollback_log.clear();
        let rollback_supervisor = FailureSupervisor::new(FailurePolicy::RollbackFailed);
        let outcome2 = rollback_supervisor.supervise(order.clone(), mount, |id: &str| {
            rollback_log.push(id.to_string())
        });
        assert!(!outcome2.stopped_early);
        assert_eq!(outcome2.attempted, 3);
        assert_eq!(
            outcome2.succeeded,
            vec!["core".to_string(), "effects".to_string()]
        );
        assert_eq!(outcome2.failed.len(), 1);
        assert_eq!(rollback_log, vec!["agent".to_string()], "失败者被回滚隔离");

        let recover = |_id: &str| -> Result<(), String> { Ok(()) };
        let outcome3 = rollback_supervisor.supervise(outcome2.failed_ids(), recover, |id: &str| {
            rollback_log.push(id.to_string())
        });
        assert!(!outcome3.stopped_early && outcome3.failed.is_empty());
        assert_eq!(outcome3.succeeded, vec!["agent".to_string()]);
    }
}
