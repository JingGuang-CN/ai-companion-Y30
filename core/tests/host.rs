//! 宿主装配门面测试：mount/unmount/render/apply 的完整生命周期

use std::collections::HashSet;
use y30_core::seams::coordinator::{Capability, PluginSpec};
use y30_core::seams::extend::{ContentAction, ContentNode, ExtensionLifetime, LayoutRequest, Operation, Phase};
use y30_core::seams::host::{HostAssembly, DEFAULT_ANCHOR_PREFIXES};
use y30_core::seams::identity::ActivationId;
use y30_core::seams::registry::RegisterError;
use y30_core::seams::ui::UiEntry;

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
    let mut act = host.new_activation("test-plugin");
    
    // mount 成功
    host.mount(&mut act).unwrap();
    
    // 注册一些资源
    host.add_entry(&mut act, UiEntry {
        slot: "core.chat".into(),
        order: 10,
        title: "Test Entry".into(),
        page_id: "test.page".into(),
        renderer: None,
    }).unwrap();
    
    host.register_service(&mut act, "test.service", "Test service").unwrap();
    
    // unmount 揭膜
    let report = host.unmount(&mut act);
    assert_eq!(report.ui_released, 1);
    assert_eq!(report.resource_released, 1);
}

#[test]
fn host_mount_duplicate_id_rejected() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act1 = host.new_activation("plugin-1");
    let id1 = act1.id();
    
    host.mount(&mut act1).unwrap();
    
    // 尝试用同一个 id 创建新激活
    let mut act2 = y30_core::seams::activation::PluginActivation::new(id1, "plugin-2");
    let result = host.mount(&mut act2);
    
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
    let mut act = host.new_activation("test-plugin");
    
    act.pause();
    
    let result = host.mount(&mut act);
    
    match result {
        Err(RegisterError::ActivationIdInUse { .. }) => {}
        _ => panic!("Expected ActivationIdInUse error for paused activation"),
    }
}

#[test]
fn host_unmount_idempotent() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    host.register_service(&mut act, "test.service", "Test").unwrap();
    
    // 第一次 unmount
    let report1 = host.unmount(&mut act);
    assert_eq!(report1.resource_released, 1);
    
    // 第二次 unmount（幂等）
    let report2 = host.unmount(&mut act);
    assert_eq!(report2.resource_released, 0);
}

#[test]
fn host_dispose_returns_id() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act = host.new_activation("test-plugin");
    let id = act.id();
    
    host.mount(&mut act).unwrap();
    
    // dispose 归还 id
    let report = host.dispose(&mut act);
    assert_eq!(report.resource_released, 0);
    
    // id 可复用
    let mut act2 = y30_core::seams::activation::PluginActivation::new(id, "plugin-2");
    host.mount(&mut act2).unwrap();
}

#[test]
fn host_pause_resume() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act = host.new_activation("test-plugin");

    host.mount(&mut act).unwrap();
    host.register_service(&mut act, "test.service", "Test").unwrap();

    // 暂停：资源查询层按 paused 状态过滤，服务应消失
    host.pause(&mut act);
    assert!(act.is_paused());
    assert_eq!(host.resources.services().len(), 0);
    assert_eq!(host.ui.entries_in("core.chat").len(), 0);

    // 恢复：资源查询层应重新可见
    host.resume(&mut act);
    assert!(!act.is_paused());
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.ui.entries_in("core.chat").len(), 0); // entries 未注册，仍为 0
}

#[test]
fn host_topo_order() {
    let host = HostAssembly::with_specs(specs());
    
    let order = host.topo_order().unwrap();
    
    // A provides cap_a, B requires cap_a → A 先于 B
    let pos_a = order.iter().position(|id| id == "A").unwrap();
    let pos_b = order.iter().position(|id| id == "B").unwrap();
    assert!(pos_a < pos_b);
}

#[test]
fn host_readiness() {
    let host = HostAssembly::with_specs(specs());
    
    // cap_a 未提供
    let provided = HashSet::new();
    let readiness = host.readiness(&provided);
    
    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(!b_readiness.is_ready());
    assert_eq!(b_readiness.missing.len(), 1);
    
    // cap_a 已提供
    let mut provided = HashSet::new();
    provided.insert(Capability("cap_a".into()));
    let readiness = host.readiness(&provided);
    
    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(b_readiness.is_ready());
}

#[test]
fn host_provided_capabilities() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    host.register_service(&mut act, "core.store", "Core store").unwrap();
    
    let caps = host.provided_capabilities();
    assert!(caps.contains(&Capability("core.store".into())));
}

#[test]
fn host_render_unknown_anchor_gap() {
    let host = HostAssembly::with_specs(specs());
    
    // 未知锚点
    let run = host.render("unknown.target");
    
    assert!(run.frames.is_empty());
    assert_eq!(run.gaps.len(), 1);
    assert_eq!(run.gaps[0].variant, "unknown-anchor");
}

#[test]
fn host_render_known_anchor() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    // 提交一个动作到已知锚点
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
    
    let run = host.render("chat.message");
    
    // 应该能渲染出帧
    assert!(!run.frames.is_empty());
    assert!(run.gaps.is_empty());
}

#[test]
fn host_add_anchor() {
    let mut host = HostAssembly::with_specs(specs());
    
    // 添加自定义锚点前缀
    host.add_anchor("custom.");
    
    // 现在 custom.target 可以被渲染
    let run = host.render("custom.target");
    assert!(run.gaps.is_empty() || run.gaps[0].variant != "unknown-anchor");
}

#[test]
fn host_claim_layout() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    let req = LayoutRequest {
        target: "workspace.root".into(),
        region: y30_core::seams::extend::Region::Left,
        preferred_size: 200,
        min_size: 100,
        max_size: 400,
        owner: ActivationId(0),
        sequence: 0,
        priority: y30_core::seams::extend::LayoutPriority::Plugin,
    };
    
    host.claim_layout(&mut act, req);
    
    // 布局协调器应该有这个请求
    assert_eq!(host.layout.len(), 1);
}

#[test]
fn host_register_transform() {
    let mut host = HostAssembly::with_specs(specs());
    
    host.register_transform("uppercase", Box::new(|base| {
        base.into_iter()
            .map(|node| match node {
                ContentNode::Text(s) => ContentNode::Text(s.to_uppercase()),
                other => other,
            })
            .collect()
    }));
    
    // 验证：通过 apply 执行 Transform 操作，确认转换器生效
    host.adopt("test.target", vec![ContentNode::Text("hello".into())]);
    
    let mut act = host.new_activation("test-plugin");
    host.mount(&mut act).unwrap();
    
    host.pipeline.submit(act.id(), ContentAction {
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
    });
    
    let applied = host.apply("test.target");
    assert!(applied.gaps.is_empty(), "Transform should be registered and execute without gap");
    assert!(!applied.effects.is_empty());
}

#[test]
fn host_adopt_and_apply() {
    let mut host = HostAssembly::with_specs(specs());
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    // 声明基态
    host.adopt("chat.message", vec![ContentNode::Text("original".into())]);
    
    // 提交一个 Append 动作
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
    let mut act = host.new_activation("test-plugin");
    
    host.mount(&mut act).unwrap();
    
    // 订阅 cap_a 的变化
    let seen = Rc::new(RefCell::new(Vec::new()));
    let seen_c = Rc::clone(&seen);
    let token = host.watch_capability(Capability("cap_a".into()), move |e| {
        seen_c.borrow_mut().push(e.kind);
    });
    
    // 注册服务（发布 Added 事件）
    host.register_service(&mut act, "cap_a", "Capability A").unwrap();
    
    assert_eq!(seen.borrow().len(), 1);
    assert_eq!(seen.borrow()[0], y30_core::seams::events::ChangeKind::Added);
    
    // unmount（发布 Removed 事件）
    host.unmount(&mut act);
    
    assert_eq!(seen.borrow().len(), 2);
    assert_eq!(seen.borrow()[1], y30_core::seams::events::ChangeKind::Removed);
    
    // 退订
    host.unwatch_capability(&Capability("cap_a".into()), token);
}

#[test]
fn default_anchor_prefixes() {
    // 验证默认锚点前缀包含常见目标
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"app."));
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"chat."));
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"sidebar."));
    assert!(DEFAULT_ANCHOR_PREFIXES.contains(&"workspace."));
}
