//! Y30 内核 —— 阶段 0：所有权骨架（seams）。
//!
//! 目标：把 Y20 里手写的枚举扩展点收敛成一个统一、可逆的「接缝骨架」——
//! 插件影响面 = 可揭的覆盖层：插件叠加在底层之上作画，底层对插件只读，
//! 停用/卸载 = revert = 揭膜，底层原貌从未被动过，因此不需要"还原/擦除"。
//!
//! 结构决策（只移植 DSH 的骨架形状，不字面照抄其 TypeScript/Cordis 代码）：
//! - 每个插件 = 一个可逆作用域：[`seams::activation::PluginActivation`]。
//! - 每次注册 = 一个句柄：[`seams::handle::RegistrationHandle`]，由属主保存，
//!   停用时按逆序（LIFO）释放，只拆自己这次落的，不误删他人。
//! - 注册落点 = 资源注册表：[`seams::registry::Registry`]（owner 校验 + 重复可诊断）。
//! - 装配顺序 = 依赖协调：[`seams::coordinator::DependencyCoordinator`]
//!   （静态拓扑 + 运行期 readiness，支持"消费者 Waiting → 提供者出现 → Active"）。
//!
//! 纯 std、零依赖：不拉网络，骨架可离线编译、可复验。

pub mod seams;

/// 阶段 0 骨架的集成测试：覆盖所有权模型的 7 条关键纪律。
/// 纯内存、零网络，`cargo test --offline` 即可复验。
#[cfg(test)]
mod tests {
    use std::collections::HashSet;

    use crate::seams::activation::PluginActivation;
    use crate::seams::coordinator::{Capability, DependencyCoordinator, PluginSpec};
    use crate::seams::extend::{
        ContentAction, ContentNode, ExtensionLifetime, ExtensionPipeline, Operation, Phase,
    };
    use crate::seams::handle::RegistrationHandle;
    use crate::seams::identity::{ActivationId, RegistrationKind};
    use crate::seams::registry::{RegisterError, Registry};
    use crate::seams::resource::ResourceRegistry;
    use crate::seams::runtime::{
        builtin_coordinator, BuiltinDriver, Frame, RenderKey, RunCoordinator, ViewDriver,
    };
    use crate::seams::scope::{Scope, ScopeKind};
    use crate::seams::ui::{Overlay, UiEntry, UiSlotRegistry};
    use crate::seams::host::{HostAssembly, UnmountReport};
    use crate::seams::layout::LayoutCoordinator;
    use crate::seams::supervisor::{FailurePolicy, FailureSupervisor};
    use crate::seams::extend::{LayoutPriority, LayoutRequest, Region};

    /// 1) Registry：注册与 owner 校验的拆除；重复可诊断；幂等释回 false。
    #[test]
    fn registry_register_unregister_and_idempotent() {
        let mut reg = Registry::new();
        let a = ActivationId(1);

        let h = reg
            .register(a, RegistrationKind::Service, "echo.echo")
            .expect("首次注册成功");
        assert_eq!(h.owner, a);
        assert!(reg.contains(&RegistrationKind::Service, "echo.echo"));

        // 同 (kind,target) 被他人占用 -> Duplicate，不覆盖。
        let b = ActivationId(2);
        let dup = reg.register(b, RegistrationKind::Service, "echo.echo");
        match dup {
            Err(RegisterError::Duplicate { existing_owner, .. }) => {
                assert_eq!(existing_owner, a);
            }
            other => panic!("期望 Duplicate，实际 {other:?}"),
        }

        // 非归属（同代但他人 owner）拆除 -> false（不误删他人）。
        let fake = RegistrationHandle {
            owner: ActivationId(2),
            kind: RegistrationKind::Service,
            target: "echo.echo".into(),
            generation: h.generation, // 同代但非属主
        };
        assert!(!reg.unregister(&fake));
        // 更早代（同 owner 不同 generation）拆除 -> false（不误拆旧代）。
        let stale = RegistrationHandle {
            owner: a,
            kind: RegistrationKind::Service,
            target: "echo.echo".into(),
            generation: h.generation + 1,
        };
        assert!(!reg.unregister(&stale));
        // 属主 + 当前代拆除 -> true。
        assert!(reg.unregister(&h));
        assert!(!reg.contains(&RegistrationKind::Service, "echo.echo"));
    }

    /// 2) Registry：确定性键快照忽略 owner/代际号，跨宿主可比、顺序稳定。
    #[test]
    fn registry_keys_sorted_is_deterministic() {
        let mut reg = Registry::new();
        let a = ActivationId(7);
        reg.register(a, RegistrationKind::Service, "echo.echo").unwrap();
        reg.register(a, RegistrationKind::UiEntry, "overlay-demo.page").unwrap();
        reg.register(a, RegistrationKind::Prompts, "agent.persona").unwrap();

        let keys = reg.keys_sorted();
        // 期望严格升序（kind 序 -> target 序）。
        for w in keys.windows(2) {
            assert!(w[0] < w[1]);
        }
        assert_eq!(reg.len(), 3);
    }

    /// 3) 共享注入：Rc<RefCell<Registry>> 可被多个消费者借用。
    #[test]
    fn registry_shared_injection() {
        let shared = Registry::new_shared();
        {
            let mut r = shared.borrow_mut();
            r.register(ActivationId(1), RegistrationKind::Event, "chat.after_response")
                .unwrap();
        }
        assert!(shared.borrow().contains(&RegistrationKind::Event, "chat.after_response"));
    }

    /// 4) Activation：逆序（LIFO）释放；幂等。
    #[test]
    fn activation_dispose_is_lifo_and_idempotent() {
        let mut reg = Registry::new();
        let mut act = PluginActivation::new(ActivationId(1), "demo");
        act.register(&mut reg, RegistrationKind::Service, "a").unwrap();
        act.register(&mut reg, RegistrationKind::Service, "b").unwrap();
        act.register(&mut reg, RegistrationKind::Service, "c").unwrap();
        assert_eq!(act.handle_count(), 3);

        let released = act.dispose(&mut reg);
        assert_eq!(released, 3);
        assert_eq!(act.handle_count(), 0);
        assert!(reg.is_empty());

        // 幂等：再释放返回 0。
        assert_eq!(act.dispose(&mut reg), 0);
        // 揭膜后回到"从未发生"的原貌：注册表完全清空。
        assert!(reg.is_empty());
    }

    /// 5) Activation：owner 隔离 —— A 释放不误删 B。
    #[test]
    fn activation_owner_isolation() {
        let mut reg = Registry::new();
        let mut a = PluginActivation::new(ActivationId(1), "a");
        let mut b = PluginActivation::new(ActivationId(2), "b");
        a.register(&mut reg, RegistrationKind::Service, "a.svc").unwrap();
        b.register(&mut reg, RegistrationKind::Service, "b.svc").unwrap();
        b.register(&mut reg, RegistrationKind::Overlay, "b.bg").unwrap();

        assert_eq!(a.dispose(&mut reg), 1);
        // B 的两条仍在。
        assert!(reg.contains(&RegistrationKind::Service, "b.svc"));
        assert!(reg.contains(&RegistrationKind::Overlay, "b.bg"));
        assert!(!reg.contains(&RegistrationKind::Service, "a.svc"));
    }

    /// 6) Activation：部分失败回滚 —— 中途一步冲突失败，已成功注册的全部被回收；
    ///    他人占用的目标不受影响。
    #[test]
    fn activation_partial_failure_rollback() {
        let mut reg = Registry::new();
        // c 抢先占用 a.svc —— 制造"他人已占坑"。
        let mut c = PluginActivation::new(ActivationId(9), "c");
        c.register(&mut reg, RegistrationKind::Service, "a.svc").unwrap();

        let mut a = PluginActivation::new(ActivationId(1), "a");
        a.register(&mut reg, RegistrationKind::Service, "a.one").unwrap();

        // a 的第二步要注册 a.svc，已被 c 占用 → 冲突（模拟构建中途失败）。
        let err = a.register(&mut reg, RegistrationKind::Service, "a.svc");
        assert!(matches!(err, Err(RegisterError::Duplicate { .. })));

        // a 回滚：只拆掉其第一条成功注册（a.one）；c 的 a.svc 不动。
        assert_eq!(a.dispose(&mut reg), 1);
        assert!(reg.contains(&RegistrationKind::Service, "a.svc"));
        assert!(!reg.contains(&RegistrationKind::Service, "a.one"));
    }

    /// 7) Coordinator：静态拓扑顺序满足 requires，且确定性（同层按 id 排序）。
    #[test]
    fn coordinator_topo_order() {
        let specs = vec![
            PluginSpec { id: "consumer".into(), provides: vec![], requires: vec![Capability("core.store".into())], ..Default::default() },
            PluginSpec { id: "provider".into(), provides: vec![Capability("core.store".into())], requires: vec![], ..Default::default() },
            PluginSpec { id: "solo".into(), provides: vec![], requires: vec![], ..Default::default() }
        ];
        let c = DependencyCoordinator::new(specs);
        let order = c.topo_order().expect("无环");
        // provider 必须先于 consumer；consumer/solo 相对次序可浮动。
        let p_idx = order.iter().position(|x| x == "provider").unwrap();
        let c_idx = order.iter().position(|x| x == "consumer").unwrap();
        assert!(p_idx < c_idx);
        assert!(order.contains(&String::from("solo")));
    }

    /// 8) Coordinator：循环依赖诊断为 Cycle。
    #[test]
    fn coordinator_cycle_detection() {
        let specs = vec![
            PluginSpec { id: "a".into(), provides: vec![Capability("a.x".into())], requires: vec![Capability("b.y".into())], ..Default::default() },
            PluginSpec { id: "b".into(), provides: vec![Capability("b.y".into())], requires: vec![Capability("a.x".into())], ..Default::default() },
        ];
        let c = DependencyCoordinator::new(specs);
        assert!(matches!(c.topo_order(), Err(crate::seams::coordinator::ResolveError::Cycle(_))));
    }

    /// 9) Coordinator：运行期 readiness —— 消费者 Waiting -> 提供者出现 -> Active。
    #[test]
    fn coordinator_readiness_transition() {
        let specs = vec![
            PluginSpec { id: "provider".into(), provides: vec![Capability("core.store".into())], requires: vec![], ..Default::default() },
            PluginSpec { id: "consumer".into(), provides: vec![], requires: vec![Capability("core.store".into())], ..Default::default() },
        ];
        let c = DependencyCoordinator::new(specs);

        // 初始：提供者未出现 -> consumer 缺 store（WaitingDependencies）。
        let provided0: HashSet<Capability> = HashSet::new();
        let r = c.readiness(&provided0).into_iter().find(|x| x.plugin_id == "consumer").unwrap();
        assert!(!r.is_ready() && r.missing.contains(&Capability("core.store".into())));

        // 提供者出现后 -> consumer 就绪（可 Active）。
        let provided1: HashSet<Capability> =
            [Capability("core.store".into())].into_iter().collect();
        let r = c.readiness(&provided1).into_iter().find(|x| x.plugin_id == "consumer").unwrap();
        assert!(r.is_ready());
    }

    /// 10) 扩展能力：管线按「阶段 → priority → 插件 id → 序号」确定性排序。
    #[test]
    fn pipeline_resolve_is_deterministic() {
        let mut pl = ExtensionPipeline::new();
        let owner = ActivationId(1);
        // 三个同 target 的动作，故意混乱提交。
        pl.submit(owner, ContentAction {
            target: "chat.message.actions".into(),
            operation: Operation::Append,
            content: ContentNode::Button { label: "low".into(), action: "a".into() },
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "low-plugin".into(),
            sequence: 0,
        });
        pl.submit(owner, ContentAction {
            target: "chat.message.actions".into(),
            operation: Operation::Append,
            content: ContentNode::Button { label: "high".into(), action: "b".into() },
            phase: Phase::BeforeRender,
            priority: 999,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "high-plugin".into(),
            sequence: 0,
        });
        pl.submit(owner, ContentAction {
            target: "chat.message.actions".into(),
            operation: Operation::Observe,
            content: ContentNode::Text("early".into()),
            phase: Phase::BeforeRender,
            priority: 1,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "mid-plugin".into(),
            sequence: 0,
        });

        let res = pl.resolve("chat.message.actions");
        let ordered = &res.ordered;
        assert_eq!(ordered.len(), 3);
        // BeforeRender 优先于 AfterRender。
        assert!(ordered[0].phase == Phase::BeforeRender && ordered[1].phase == Phase::BeforeRender);
        assert_eq!(ordered[2].phase, Phase::AfterRender);
        // 同 phase 内 high-plugin(priority 999) 在 mid-plugin(priority 1) 前。
        assert_eq!(ordered[0].source_plugin, "high-plugin");
        assert_eq!(ordered[1].source_plugin, "mid-plugin");
        // 无冲突（Append/Observe 可共存）。
        assert!(res.conflicts.is_empty());
    }

    /// 11) 扩展能力：冲突诊断 —— Replace×Replace 与任何 Veto 均被报告，不静默覆盖。
    #[test]
    fn pipeline_detects_conflicts() {
        let mut pl = ExtensionPipeline::new();
        let owner = ActivationId(1);
        let mk = |source: &str, op: Operation| -> ContentAction {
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
        pl.submit(owner, mk("a", Operation::Replace));
        pl.submit(owner, mk("b", Operation::Replace));
        pl.submit(owner, mk("c", Operation::Veto));

        let res = pl.resolve("chat.composer.input");
        assert_eq!(res.conflicts.len(), 3); // a↔b (Replace), a↔c (Veto), b↔c (Veto)
    }

    /// 11b) 阶段 3：内容动作与 Activation 绑定；运行期增量 revert，无需重启宿主。
    #[test]
    fn pipeline_revert_is_incremental_and_reversible() {
        let mut pl = ExtensionPipeline::new();
        let a = ActivationId(1);
        let b = ActivationId(2);
        const T: &str = "chat.message.actions";
        let mk = |label: &str, op: Operation| -> ContentAction {
            ContentAction {
                target: T.into(),
                operation: op,
                content: ContentNode::Button { label: label.into(), action: label.into() },
                phase: Phase::AfterRender,
                priority: 0,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: label.into(),
                sequence: 0,
            }
        };

        // 运行期增量 apply：A 提交两个、B 提交一个。
        pl.submit(a, mk("a1", Operation::Append));
        pl.submit(a, mk("a2", Operation::Append));
        pl.submit(b, mk("b1", Operation::Append));
        assert_eq!(pl.resolve(T).ordered.len(), 3);

        // revert_one 只揭 A 最近一次（a2），a1/b1 仍在；顺序可见由 scheme 决定，条数即可。
        let popped = pl.revert_one(a).expect("A 应有可回收项");
        assert_eq!(popped.source_plugin, "a2");
        assert_eq!(pl.resolve(T).ordered.len(), 2);

        // dispose_owner 逆序揭掉 A 剩余全部（a1），B 的 b1 不受影响。
        assert_eq!(pl.dispose_owner(a), 1);
        let res = pl.resolve(T);
        assert_eq!(res.ordered.len(), 1);
        assert_eq!(res.ordered[0].source_plugin, "b1");

        // B 也停用 -> 全部归空。
        assert_eq!(pl.dispose_owner(b), 1);
        assert!(pl.resolve(T).ordered.is_empty());
    }

    /// 16) 阶段 4：作用域注入即「膜」——provide/get/inject 幂等；clear/dispose 即揭膜。
    #[test]
    fn scope_injection_is_reversible_membrane() {
        // 独立 Scope：同名同类别覆盖，clear 清空。
        let mut s = Scope::new();
        s.provide(ScopeKind::Service, "core.store", "store://json");
        s.provide(ScopeKind::Service, "core.store", "store://v2"); // 覆盖
        assert_eq!(s.get(ScopeKind::Service, "core.store"), Some("store://v2"));
        s.provide(ScopeKind::Config, "agent_max_steps", "8");
        assert_eq!(s.len(), 2);
        s.clear();
        assert!(s.is_empty() && s.get(ScopeKind::Service, "core.store").is_none());

        // 作用域挂在 Activation 上，dispose 一并揭膜。
        let mut reg = Registry::new();
        let mut act = PluginActivation::new(ActivationId(9), "scope-demo");
        act.inject(ScopeKind::Service, "core.store", "store://json");
        act.inject(ScopeKind::Resource, "overlay.bg", "background");
        assert_eq!(act.scope().len(), 2);
        act.dispose(&mut reg);
        assert!(act.scope().is_empty()); // 注入的引用已随入境揭膜
    }

    /// 17) 阶段 4：内置驱动器把标准节点集转成可执行帧，零缺口、顺序确定。
    #[test]
    fn runtime_builtin_driver_materializes_frames() {
        let mut pl = ExtensionPipeline::new();
        let owner = ActivationId(1);
        const T: &str = "chat.message.body";
        let act = |node: ContentNode| ContentAction {
            target: T.into(),
            operation: Operation::Append,
            content: node,
            phase: Phase::BeforeRender,
            priority: 0,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "star-plugin".into(),
            sequence: 0,
        };
        pl.submit(owner, act(ContentNode::Text("hi".into())));
        pl.submit(owner, act(ContentNode::Markdown("# t".into())));
        pl.submit(owner, act(ContentNode::IframePanel("<script>live()</script>".into())));
        pl.submit(owner, act(ContentNode::Image("bg.png".into())));
        pl.submit(owner, act(ContentNode::Button { label: "go".into(), action: "ok".into() }));

        let run = builtin_coordinator().run(&pl, T);
        assert!(run.is_clean(), "内置节点应全部可表达，缺口={:?}", run.gaps);
        assert_eq!(run.frames.len(), 5);
        // Panel 帧应是最丰富的独立文档（iframe 渲染舱）。
        let panel_frames: Vec<&Frame> =
            run.frames.iter().filter(|f| matches!(f.render_key, RenderKey::Panel { .. })).collect();
        assert_eq!(panel_frames.len(), 1);
        assert_eq!(run.frames[1].render_key, RenderKey::Markdown("# t".into()));
    }

    /// 18) 阶段 4：内置驱动对开放式 `Custom` 节点上报 `Gap`（宿主协议缺口），不 panic、不丢弃。
    #[test]
    fn runtime_reports_custom_as_gap_not_crash() {
        let mut pl = ExtensionPipeline::new();
        let owner = ActivationId(2);
        const T: &str = "composer.hud";
        let node = ContentNode::Custom { name: "particles".into(), payload: "rain=on".into() };
        pl.submit(owner, ContentAction {
            target: T.into(),
            operation: Operation::Append,
            content: node,
            phase: Phase::AfterRender,
            priority: 0,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "effects".into(),
            sequence: 0,
        });

        let run = builtin_coordinator().run(&pl, T);
        assert!(run.frames.is_empty());
        assert_eq!(run.gaps.len(), 1);
        assert_eq!(run.gaps[0].variant, "Custom:particles");
        assert!(run.gaps[0].message.contains("宿主协议缺口"));
    }

    /// 19) 阶段 4：协议不封顶——注册一个识别 `Custom:particles` 的新驱动器即可表达，
    ///     无需改内容协议、无需插件迁就宿主。
    #[test]
    fn runtime_protocol_is_open_via_new_driver() {
        struct ParticleDriver { inner: BuiltinDriver }
        // 只扩展 Custom:particles，其余透传给内置。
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

        let mut pl = ExtensionPipeline::new();
        let owner = ActivationId(3);
        const T: &str = "composer.hud";
        pl.submit(owner, ContentAction {
            target: T.into(),
            operation: Operation::Append,
            content: ContentNode::Custom { name: "particles".into(), payload: "rain=on".into() },
            phase: Phase::AfterRender,
            priority: 0,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "effects".into(),
            sequence: 0,
        });

        let run = RunCoordinator::new(ParticleDriver { inner: BuiltinDriver }).run(&pl, T);
        assert!(run.is_clean());
        assert_eq!(run.frames.len(), 1);
        match &run.frames[0].render_key {
            RenderKey::Panel { document } => assert!(document.contains("data-particles")),
            other => panic!("期望可执行 Panel 帧，实际 {other:?}"),
        }
    }

    /// 20) 阶段 5：宿主侧装配门面 —— mount/render/unmount 一次揭膜，单一入口。
    #[test]
    fn host_assembly_unmount_peels_everything_at_once() {
        let mut host = HostAssembly::with_specs(vec![PluginSpec {
            id: "a".into(),
            provides: vec![Capability("core.foo".into())],
            requires: vec![],
            ..Default::default()
        }]);
        const T: &str = "chat.message.body";
        let act = |src: &str| ContentAction {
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

        // 装配 A：资源 + UI 入口 + 内容动作 + 作用域注入。
        host.resources.register_service(&mut a, "core.foo", "foo svc").unwrap();
        host.add_entry(&mut a, UiEntry {
            slot: "core.chat".into(),
            order: 1,
            title: "A".into(),
            page_id: "a.page".into(),
            renderer: None,
        }).unwrap();
        host.pipeline.submit(a.id(), act("a"));
        host.inject(&mut a, ScopeKind::Service, "core.store", "json");
        // 装配 B：UI 入口 + 内容动作。
        host.add_entry(&mut b, UiEntry {
            slot: "core.chat".into(),
            order: 2,
            title: "B".into(),
            page_id: "b.page".into(),
            renderer: None,
        }).unwrap();
        host.pipeline.submit(b.id(), act("b"));

        // 服务接缝 × 依赖协调联动：A 提供的 core.foo 被资源接缝汇总。
        let provided = host.provided_capabilities();
        assert!(provided.contains(&Capability("core.foo".into())));
        // 可执行膜：两个插件的动作都在。
        assert_eq!(host.render(T).frames.len(), 2);
        assert_eq!(host.ui.entries_in("core.chat").len(), 2);
        assert_eq!(a.scope().get(ScopeKind::Service, "core.store"), Some("json"));

        // 一次 unmount = 揭膜 A 的全部（UI + 资源 + 动作 + 作用域），B 不受影响。
        let report = host.unmount(&mut a);
        assert_eq!(report.ui_released, 1);
        assert_eq!(report.resource_released, 1);
        assert_eq!(report.action_reverted, 1);
        assert!(!host.provided_capabilities().contains(&Capability("core.foo".into())));
        let ent = host.ui.entries_in("core.chat");
        assert_eq!(ent.len(), 1);
        assert_eq!(ent[0].page_id, "b.page");
        let run = host.render(T);
        assert_eq!(run.frames.len(), 1);
        assert_eq!(run.frames[0].source, "b");
        assert!(a.scope().is_empty(), "作用域注入已随揭膜清空");

        // 幂等：重复 unmount 同一激活返回全 0。
        let again = host.unmount(&mut a);
        assert_eq!(again, UnmountReport::default());

        // B 也停用 -> 全部归空。
        let report_b = host.unmount(&mut b);
        assert_eq!(report_b.ui_released, 1);
        assert_eq!(report_b.action_reverted, 1);
        assert!(host.ui.entries_in("core.chat").is_empty());
        assert!(host.render(T).frames.is_empty());
    }

    /// 12) UI 接缝：入口/覆盖层纳入所有权；停用 = 揭膜（条目消失），他人不受影响。
    #[test]
    fn ui_slots_reversible_on_dispose() {
        let ui = UiSlotRegistry::default();
        let mut a = PluginActivation::new(ActivationId(1), "a");
        let mut b = PluginActivation::new(ActivationId(2), "b");

        // A 注册一个入口 + 一个背景覆盖层。
        ui.claim_entry(&mut a, UiEntry {
            slot: "core.chat".into(),
            order: 1,
            title: "A 页".into(),
            page_id: "a.page".into(),
            renderer: None,
        }).unwrap();
        ui.claim_overlay(&mut a, Overlay {
            slot: "background".into(),
            order: 0,
            overlay_id: "a.bg".into(),
            content: "<div>背景</div>".into(),
        }).unwrap();
        // B 注册另一个入口（同槽位，A/B 共存）。B 复用 a.page 会冲突——改用独立 id。
        ui.claim_entry(&mut b, UiEntry {
            slot: "core.chat".into(),
            order: 2,
            title: "B 页".into(),
            page_id: "b.page".into(),
            renderer: None,
        }).unwrap();

        // 两插件共存。
        assert_eq!(ui.entries_in("core.chat").len(), 2);
        assert_eq!(ui.overlays_in("background").len(), 1);

        // 停用 A -> A 的入口与背景一起被揭膜，B 不受影响。
        assert_eq!(ui.dispose(&mut a), 2);
        let ent = ui.entries_in("core.chat");
        assert_eq!(ent.len(), 1);
        assert_eq!(ent[0].page_id, "b.page");
        assert!(ui.overlays_in("background").is_empty());
        // B 的入口仍可正常停用。
        assert_eq!(ui.dispose(&mut b), 1);
        assert!(ui.entries_in("core.chat").is_empty());
    }

    /// 13) 资源接缝：service/prompt/parser/event 统一进所有权；停用揭膜 + owner 隔离。
    #[test]
    fn resource_seam_reversible_on_dispose() {
        let res = ResourceRegistry::default();
        let mut a = PluginActivation::new(ActivationId(1), "a");
        let mut b = PluginActivation::new(ActivationId(2), "b");

        res.register_service(&mut a, "a.svc", "A 服务").unwrap();
        res.register_prompt(&mut a, "a.persona", "A 人设").unwrap();
        res.register_event(&mut b, "chat.after_response", "b.tts.speak").unwrap();
        res.register_parser(&mut b, "diary", "日记解析器").unwrap();

        assert_eq!(res.services().len(), 1);
        assert_eq!(res.prompts().len(), 1);
        assert_eq!(res.events().len(), 1);
        assert_eq!(res.parsers().len(), 1);

        // 停用 A -> A 的 service/prompt 揭膜，B 的 event/parser 不受影响。
        assert_eq!(res.dispose(&mut a), 2);
        assert!(res.services().is_empty());
        assert!(res.prompts().is_empty());
        assert_eq!(res.events().len(), 1);
        assert_eq!(res.parsers().len(), 1);

        // B 停用后全部归空。
        assert_eq!(res.dispose(&mut b), 2);
        assert!(res.events().is_empty() && res.parsers().is_empty());
    }

    /// 14) 资源接缝 × 依赖协调联动：提供者注册 -> 消费者 Waiting->Active；
    ///     提供者停用 -> 消费者回 Waiting。
    #[test]
    fn resource_connects_to_coordinator_readiness() {
        let specs = vec![
            PluginSpec { id: "provider".into(), provides: vec![Capability("core.store".into())], requires: vec![], ..Default::default() },
            PluginSpec { id: "consumer".into(), provides: vec![], requires: vec![Capability("core.store".into())], ..Default::default() },
        ];
        let c = DependencyCoordinator::new(specs);
        let res = ResourceRegistry::default();
        let mut provider = PluginActivation::new(ActivationId(1), "provider");

        // 提供者未注册 -> consumer 缺 core.store（WaitingDependencies）。
        let missing0 = c.readiness(&res.provided_capabilities().into_iter().collect())
            .into_iter().find(|x| x.plugin_id == "consumer").unwrap().missing;
        assert_eq!(missing0, vec![Capability("core.store".into())]);

        // 提供者注册 core.store -> consumer 就绪（Active）。
        res.register_service(&mut provider, "core.store", "存储").unwrap();
        let r1 = c.readiness(&res.provided_capabilities().into_iter().collect())
            .into_iter().find(|x| x.plugin_id == "consumer").unwrap();
        assert!(r1.is_ready());

        // 提供者停用 -> core.store 消失 -> consumer 回 Waiting。
        res.dispose(&mut provider);
        let missing1 = c.readiness(&res.provided_capabilities().into_iter().collect())
            .into_iter().find(|x| x.plugin_id == "consumer").unwrap().missing;
        assert_eq!(missing1, vec![Capability("core.store".into())]);
    }

    /// 21) 阶段 6：C 类布局协调器 —— 同区域互斥、先到先得；随属主逆序揭膜。
    #[test]
    fn layout_coordinator_adjudicates_regions_and_peels_by_owner() {
        let mut lc = LayoutCoordinator::new();
        let a = ActivationId(1);
        let b = ActivationId(2);
        let c = ActivationId(3);
        let req = |owner, region: Region| LayoutRequest {
            target: "actor-stage".into(),
            region,
            preferred_size: 320,
            min_size: 160,
            max_size: 480,
            owner,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        };

        // 先到先得：A 先占 Left，B/D 后到 Left 被碾压；C 占 Underlay 独立成功。
        lc.claim(a, req(a, Region::Left));
        lc.claim(b, req(b, Region::Left));
        let _c = lc.claim(c, req(c, Region::Underlay));
        lc.claim(a, req(a, Region::Left)); // 同一 owner 二次请求同区域，亦是后到 -> 被碾压

        let ad = lc.adjudicate();
        // 两个区域的胜者：Left->A（先到）、Underlay->C。
        assert_eq!(ad.winners.len(), 2);
        let left_winner = ad.winners.iter().find(|r| r.region == Region::Left).unwrap();
        assert_eq!(left_winner.owner, a);
        assert!(ad.winners.iter().any(|r| r.region == Region::Underlay && r.owner == c));
        // 被碾压：B 与 A 的二次请求，都输给 A（先到胜者）。
        assert_eq!(ad.yielded.len(), 2);
        assert!(ad.yielded.iter().all(|(_, win)| win.owner == a));

        // 逆序揭膜 A：A 的两个 Left 请求只算"本次激活登记"，被 dispose 后剩下 B 作为 Left 胜者。
        assert_eq!(lc.dispose_owner(a), 2);
        let ad2 = lc.adjudicate();
        let left_winner2 = ad2.winners.iter().find(|r| r.region == Region::Left).unwrap();
        assert_eq!(left_winner2.owner, b, "A 揭膜后，Left 让位给先到的 B");
        assert_eq!(lc.dispose_owner(c), 1);
        assert!(lc.adjudicate().winners.iter().find(|r| r.region == Region::Underlay).is_none());
        // 幂等：重复揭膜已清空的 owner 返回 0。
        assert_eq!(lc.dispose_owner(a), 0);
    }

    /// 22) 阶段 6：FailureSupervisor —— 急停 / 部分失败回滚 / 恢复三种语义。
    #[test]
    fn supervisor_handles_emergency_rollback_and_recovery() {
        let order = vec!["core".to_string(), "agent".to_string(), "effects".to_string()];
        let mut rollback_log: Vec<String> = Vec::new();
        // agent 总失败；rollback 记录被隔离的插件。mount 无捕获，可拷；rollback 捕获 &mut log，
        // 非 Copy，故每次 supervise 内联新建（串行借用，NLL 允许）。
        let mount = |id: &str| -> Result<(), String> {
            if id == "agent" { Err("缺少依赖 core.x".into()) } else { Ok(()) }
        };

        // (a) 急停：agent 失败即停，effects 不尝试、不回滚。
        let stop = FailureSupervisor::new(FailurePolicy::EmergencyStop);
        let o1 = stop.supervise(order.clone(), mount, |id: &str| rollback_log.push(id.to_string()));
        assert_eq!(o1.attempted, 2, "急停后 effects 不再尝试");
        assert!(o1.stopped_early);
        assert_eq!(o1.succeeded, vec!["core".to_string()]);
        assert_eq!(o1.failed.len(), 1);
        assert!(!o1.succeeded.contains(&"effects".to_string()), "急停后 effects 未被尝试装配");

        // (b) 部分失败回滚：agent 失败即隔离回滚，effects 照常装配。
        rollback_log.clear();
        let el = FailureSupervisor::new(FailurePolicy::RollbackFailed);
        let o2 = el.supervise(order.clone(), mount, |id: &str| rollback_log.push(id.to_string()));
        assert!(!o2.stopped_early);
        assert_eq!(o2.attempted, 3);
        assert_eq!(o2.succeeded, vec!["core".to_string(), "effects".to_string()]);
        assert_eq!(o2.failed.len(), 1);
        assert_eq!(rollback_log, vec!["agent".to_string()], "失败者被回滚隔离");

        // (c) 恢复：把失败者再喂给 supervise（依赖补齐后）即转成功。
        let recover = |_id: &str| -> Result<(), String> { Ok(()) }; // 短暂故障已恢复
        let o3 = el.supervise(o2.failed_ids(), recover, |id: &str| rollback_log.push(id.to_string()));
        assert!(!o3.stopped_early && o3.failed.is_empty());
        assert_eq!(o3.succeeded, vec!["agent".to_string()]);
    }
}