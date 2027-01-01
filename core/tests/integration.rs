//! 集成测试：跨模块完整场景验证

use std::collections::HashSet;
use y30_core::seams::coordinator::{Capability, PluginSpec};
use y30_core::seams::extend::{ContentAction, ContentNode, ExtensionLifetime, LayoutPriority, LayoutRequest, Operation, Phase, Region};
use y30_core::seams::host::HostAssembly;
use y30_core::seams::ui::UiEntry;

#[test]
fn integration_full_plugin_lifecycle() {
    // 完整生命周期：mount → register → use → unmount → verify cleanup
    let specs = vec![PluginSpec {
        id: "test-plugin".into(),
        provides: vec![Capability("test.cap".into())],
        requires: vec![],
        optional: vec![],
        after: vec![],
    }];
    
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("test-plugin");
    
    // 1. mount
    host.mount(&mut act).unwrap();
    
    // 2. 注册各种资源
    host.add_entry(&mut act, UiEntry {
        slot: "core.chat".into(),
        order: 10,
        title: "Test Entry".into(),
        page_id: "test.page".into(),
        renderer: None,
    }).unwrap();
    
    host.register_service(&mut act, "test.service", "Test service").unwrap();
    
    host.pipeline.submit(act.id(), ContentAction {
        target: "chat.message".into(),
        operation: Operation::Append,
        content: ContentNode::Text("test".into()),
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 0,
    });
    
    let act_id = act.id();
    host.claim_layout(&mut act, LayoutRequest {
        target: "workspace.root".into(),
        region: Region::Left,
        preferred_size: 200,
        min_size: 100,
        max_size: 400,
        owner: act_id,
        sequence: 0,
        priority: LayoutPriority::Plugin,
    });
    
    // 3. 验证资源已注册
    assert_eq!(host.ui.entries_in("core.chat").len(), 1);
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.pipeline.len(), 1);
    assert_eq!(host.layout.len(), 1);
    
    // 4. unmount
    let report = host.unmount(&mut act);
    
    // 5. 验证全部清理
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
    // 多插件共存：A 和 B 各自注册资源，互不干扰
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
    
    // A 注册资源
    host.add_entry(&mut act_a, UiEntry {
        slot: "core.chat".into(),
        order: 10,
        title: "Entry A".into(),
        page_id: "page.a".into(),
        renderer: None,
    }).unwrap();
    
    host.register_service(&mut act_a, "service.a", "Service A").unwrap();
    
    // B 注册资源
    host.add_entry(&mut act_b, UiEntry {
        slot: "core.chat".into(),
        order: 20,
        title: "Entry B".into(),
        page_id: "page.b".into(),
        renderer: None,
    }).unwrap();
    
    host.register_service(&mut act_b, "service.b", "Service B").unwrap();
    
    // 验证两者共存
    assert_eq!(host.ui.entries_in("core.chat").len(), 2);
    assert_eq!(host.resources.services().len(), 2);
    
    // 停用 A，B 不受影响
    host.unmount(&mut act_a);
    
    assert_eq!(host.ui.entries_in("core.chat").len(), 1);
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.ui.entries_in("core.chat")[0].page_id, "page.b");
}

#[test]
fn integration_dependency_linkage() {
    // 依赖联动：A 提供 cap_a，B 依赖 cap_a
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
    
    // A 注册服务
    host.register_service(&mut act_a, "cap_a", "Capability A").unwrap();
    
    // B 的就绪状态
    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);
    
    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(b_readiness.is_ready());
    
    // A 停用后，B 变为未就绪
    host.unmount(&mut act_a);
    
    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);
    
    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(!b_readiness.is_ready());
    assert_eq!(b_readiness.missing.len(), 1);
}

#[test]
fn integration_pause_resume_visibility() {
    // 暂停/恢复：pause 后消费端查不到，resume 后恢复
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("test-plugin");

    host.mount(&mut act).unwrap();
    host.register_service(&mut act, "test.service", "Test").unwrap();

    // 正常状态
    assert_eq!(host.resources.services().len(), 1);

    // pause：资源查询层按 paused 状态过滤，服务消失
    host.pause(&mut act);
    assert!(act.is_paused());
    assert_eq!(host.resources.services().len(), 0);
    assert_eq!(host.ui.entries_in("core.chat").len(), 0);

    // resume：恢复状态，资源重新可见
    host.resume(&mut act);
    assert!(!act.is_paused());
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.ui.entries_in("core.chat").len(), 0); // entries 未注册，仍为 0
}

#[test]
fn integration_pause_hides_pipeline_actions() {
    // 漏洞一·端到端回归：pause 必须同时隐藏该激活在 ExtensionPipeline 里的
    // 内容动作（render 帧 / apply 效果随之消失），resume 后恢复 ——
    // 不再只对 UI/资源生效、对内容动作失效。
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("test-plugin");

    host.mount(&mut act).unwrap();
    host.pipeline.submit(act.id(), ContentAction {
        target: "chat.message".into(),
        operation: Operation::Append,
        content: ContentNode::Text("test".into()),
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 0,
    });

    // 正常：帧可见。
    assert_eq!(host.render("chat.message").frames.len(), 1);

    // pause：内容动作被整体隐藏（不释放）。
    host.pause(&mut act);
    assert!(act.is_paused());
    assert!(host.pipeline.resolve("chat.message").ordered.is_empty());
    assert!(host.render("chat.message").frames.is_empty());

    // resume：恢复可见。
    host.resume(&mut act);
    assert_eq!(host.render("chat.message").frames.len(), 1);

    // pause 后 unmount：暂停集合里的残留 id 必须被清理（隐形状态炸弹），
    // 揭膜后同 id 复用的新激活不应继承"隐藏态"。
    host.pause(&mut act);
    host.unmount(&mut act);
    assert!(!act.is_paused());
}

#[test]
fn integration_layout_conflict_resolution() {
    // 布局冲突：A 和 B 都请求 Left 区域，高优先级胜出
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act_a = host.new_activation("plugin-a");
    let mut act_b = host.new_activation("plugin-b");
    
    host.mount(&mut act_a).unwrap();
    host.mount(&mut act_b).unwrap();
    
    let act_a_id = act_a.id();
    let act_b_id = act_b.id();
    
    // A 请求 Left，优先级 Plugin
    host.claim_layout(&mut act_a, LayoutRequest {
        target: "workspace.root".into(),
        region: Region::Left,
        preferred_size: 200,
        min_size: 100,
        max_size: 400,
        owner: act_a_id,
        sequence: 0,
        priority: LayoutPriority::Plugin,
    });
    
    // B 请求 Left，优先级 User（更高）
    host.claim_layout(&mut act_b, LayoutRequest {
        target: "workspace.root".into(),
        region: Region::Left,
        preferred_size: 300,
        min_size: 150,
        max_size: 500,
        owner: act_b_id,
        sequence: 0,
        priority: LayoutPriority::User,
    });
    
    // B 胜出
    let adj = host.layout.adjudicate();
    assert_eq!(adj.winners.len(), 1);
    assert_eq!(adj.winners[0].owner, act_b.id());
    
    // A 停用后，B 仍胜出
    host.unmount(&mut act_a);
    let adj = host.layout.adjudicate();
    assert_eq!(adj.winners.len(), 1);
    assert_eq!(adj.winners[0].owner, act_b.id());
}

#[test]
fn integration_content_pipeline_deterministic() {
    // 内容管线确定性：同样的插件集合跑两次，结果完全一致
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    // 提交多个动作
    for i in 0..5 {
        host.pipeline.submit(act.id(), ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Text(format!("content-{}", i)),
            phase: Phase::AfterRender,
            priority: (i * 10) as i32,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: format!("plugin-{}", i),
            sequence: 0,
        });
    }
    
    // 第一次解析
    let resolved1 = host.pipeline.resolve("chat.message");
    
    // 第二次解析
    let resolved2 = host.pipeline.resolve("chat.message");
    
    // 结果完全一致
    assert_eq!(resolved1.ordered.len(), resolved2.ordered.len());
    for (a, b) in resolved1.ordered.iter().zip(resolved2.ordered.iter()) {
        assert_eq!(a.source_plugin, b.source_plugin);
        assert_eq!(a.priority, b.priority);
        assert_eq!(a.sequence, b.sequence);
    }
}

#[test]
fn integration_permanent_vs_semipermanent() {
    // 永久型 vs 半永久型：dispose_owner 只回收半永久型
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    // 提交常驻动作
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
    
    // 提交半永久动作
    host.pipeline.submit(act.id(), ContentAction {
        target: "chat.message".into(),
        operation: Operation::Append,
        content: ContentNode::Text("semipermanent".into()),
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 0,
    });
    
    assert_eq!(host.pipeline.len(), 2);
    assert_eq!(host.pipeline.permanent_len(), 1);
    
    // unmount 只回收半永久型
    let report = host.unmount(&mut act);
    assert_eq!(report.action_reverted, 1);
    assert_eq!(host.pipeline.permanent_len(), 1);
    
    // 常驻动作仍在
    let resolved = host.pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "host");
}

#[test]
fn integration_temporary_binding_cleanup() {
    // 临时型绑定：任务结束后自动清理
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    // 绑定到 message-123
    host.pipeline.submit_bound(act.id(), "msg-123", ContentAction {
        target: "chat.message".into(),
        operation: Operation::Append,
        content: ContentNode::Text("temporary".into()),
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::Temporary,
        source_plugin: "test-plugin".into(),
        sequence: 0,
    });
    
    assert_eq!(host.pipeline.len(), 1);
    assert_eq!(host.pipeline.binding_len("msg-123"), 1);
    
    // 任务结束，按绑定键回收
    let released = host.pipeline.revert_binding("msg-123");
    assert_eq!(released, 1);
    assert_eq!(host.pipeline.len(), 0);
    assert_eq!(host.pipeline.binding_len("msg-123"), 0);
}

#[test]
fn integration_render_and_apply() {
    // 渲染和应用：render 产出帧，apply 产出效果
    let specs = vec![];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    // 声明基态
    host.adopt("chat.message", vec![ContentNode::Text("original".into())]);
    
    // 提交动作
    host.pipeline.submit(act.id(), ContentAction {
        target: "chat.message".into(),
        operation: Operation::Append,
        content: ContentNode::Text("appended".into()),
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 0,
    });
    
    // render 产出帧
    let run = host.render("chat.message");
    assert_eq!(run.frames.len(), 1);
    assert!(run.gaps.is_empty());
    
    // apply 产出效果
    let applied = host.apply("chat.message");
    assert!(!applied.vetoed);
    assert!(applied.gaps.is_empty());
    assert!(!applied.effects.is_empty());
}
