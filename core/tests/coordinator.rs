//! 依赖协调器测试：拓扑排序、循环检测、运行期就绪判定

use std::collections::HashSet;
use y30_core::seams::coordinator::{Capability, DependencyCoordinator, PluginSpec, ResolveError};

fn spec(id: &str, provides: Vec<&str>, requires: Vec<&str>) -> PluginSpec {
    PluginSpec {
        id: id.into(),
        provides: provides.into_iter().map(|s| Capability(s.into())).collect(),
        requires: requires.into_iter().map(|s| Capability(s.into())).collect(),
        optional: vec![],
        after: vec![],
    }
}

#[test]
fn topo_order_provider_before_consumer() {
    // A provides "core.store", B requires "core.store"
    // 期望：A 排在 B 前面
    let specs = vec![
        spec("B", vec![], vec!["core.store"]),
        spec("A", vec!["core.store"], vec![]),
    ];
    
    let coord = DependencyCoordinator::new(specs);
    let order = coord.topo_order().unwrap();
    
    let pos_a = order.iter().position(|id| id == "A").unwrap();
    let pos_b = order.iter().position(|id| id == "B").unwrap();
    
    assert!(pos_a < pos_b, "A should come before B, but got {:?}", order);
}

#[test]
fn topo_order_cycle_detection() {
    // A requires B, B requires A → 循环依赖
    let _specs = vec![
        spec("A", vec![], vec!["cap_b"]),
        spec("B", vec!["cap_b"], vec!["cap_a"]),
    ];
    
    // 这里 A 需要 cap_a（由谁提供？没有），B 需要 cap_b（由 B 自己提供）
    // 实际上 A 需要 cap_a 但没人提供，所以 A 永远 Waiting
    // 但这不是循环，只是 A 无法就绪
    
    // 真正的循环：A provides cap_a, requires cap_b; B provides cap_b, requires cap_a
    let specs = vec![
        PluginSpec {
            id: "A".into(),
            provides: vec![Capability("cap_a".into())],
            requires: vec![Capability("cap_b".into())],
            optional: vec![],
            after: vec![],
        },
        PluginSpec {
            id: "B".into(),
            provides: vec![Capability("cap_b".into())],
            requires: vec![Capability("cap_a".into())],
            optional: vec![],
            after: vec![],
        },
    ];
    
    let coord = DependencyCoordinator::new(specs);
    let result = coord.topo_order();
    
    match result {
        Err(ResolveError::Cycle(cycle)) => {
            // 循环包含 A 和 B
            assert!(cycle.contains(&"A".to_string()));
            assert!(cycle.contains(&"B".to_string()));
        }
        _ => panic!("Expected Cycle error, got {:?}", result),
    }
}

#[test]
fn topo_order_deterministic() {
    let specs = vec![
        spec("C", vec!["cap_c"], vec!["cap_a"]),
        spec("A", vec!["cap_a"], vec![]),
        spec("B", vec!["cap_b"], vec!["cap_a"]),
    ];
    
    let coord = DependencyCoordinator::new(specs);
    let order1 = coord.topo_order().unwrap();
    let order2 = coord.topo_order().unwrap();
    
    // 多次调用结果一致
    assert_eq!(order1, order2);
}

#[test]
fn topo_order_optional_missing_no_block() {
    // B optional "cap_x"，但没人提供 → B 仍能 Active（不阻塞）
    let specs = vec![
        PluginSpec {
            id: "B".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![Capability("cap_x".into())],
            after: vec![],
        },
    ];
    
    let coord = DependencyCoordinator::new(specs);
    let order = coord.topo_order().unwrap();
    
    // B 在拓扑序中（optional 缺失不影响拓扑）
    assert!(order.contains(&"B".to_string()));
}

#[test]
fn topo_order_optional_present_affects_order() {
    // A provides "cap_x", B optional "cap_x" → A 先于 B
    let specs = vec![
        PluginSpec {
            id: "A".into(),
            provides: vec![Capability("cap_x".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        },
        PluginSpec {
            id: "B".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![Capability("cap_x".into())],
            after: vec![],
        },
    ];
    
    let coord = DependencyCoordinator::new(specs);
    let order = coord.topo_order().unwrap();
    
    let pos_a = order.iter().position(|id| id == "A").unwrap();
    let pos_b = order.iter().position(|id| id == "B").unwrap();
    
    assert!(pos_a < pos_b, "A should come before B when B optionally depends on A");
}

#[test]
fn topo_order_after_pure_ordering() {
    // B after A → A 先于 B（纯排序，不影响 readiness）
    let specs = vec![
        PluginSpec {
            id: "A".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        },
        PluginSpec {
            id: "B".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec!["A".into()],
        },
    ];
    
    let coord = DependencyCoordinator::new(specs);
    let order = coord.topo_order().unwrap();
    
    let pos_a = order.iter().position(|id| id == "A").unwrap();
    let pos_b = order.iter().position(|id| id == "B").unwrap();
    
    assert!(pos_a < pos_b, "A should come before B due to 'after' constraint");
}

#[test]
fn readiness_all_provided() {
    let specs = vec![
        spec("A", vec!["cap_a"], vec![]),
        spec("B", vec!["cap_b"], vec!["cap_a"]),
    ];
    
    let coord = DependencyCoordinator::new(specs);
    
    // 所有能力都已提供
    let mut provided = HashSet::new();
    provided.insert(Capability("cap_a".into()));
    provided.insert(Capability("cap_b".into()));
    
    let readiness = coord.readiness(&provided);
    
    // A 和 B 都就绪（missing 为空）
    for r in readiness {
        assert!(r.missing.is_empty(), "Plugin {} should be ready, but missing {:?}", r.plugin_id, r.missing);
    }
}

#[test]
fn readiness_missing_dependency() {
    let specs = vec![
        spec("A", vec![], vec![]),
        spec("B", vec![], vec!["cap_a"]),
    ];
    
    let coord = DependencyCoordinator::new(specs);
    
    // cap_a 未提供
    let provided = HashSet::new();
    
    let readiness = coord.readiness(&provided);
    
    // B 缺少 cap_a
    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert_eq!(b_readiness.missing.len(), 1);
    assert_eq!(b_readiness.missing[0], Capability("cap_a".into()));
}

#[test]
fn readiness_optional_missing_still_ready() {
    let specs = vec![
        PluginSpec {
            id: "B".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![Capability("cap_x".into())],
            after: vec![],
        },
    ];
    
    let coord = DependencyCoordinator::new(specs);
    
    // cap_x 未提供
    let provided = HashSet::new();
    
    let readiness = coord.readiness(&provided);
    
    // B 仍就绪（optional 缺失不阻塞）
    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(b_readiness.missing.is_empty(), "B should be ready even if optional dependency is missing");
}

#[test]
fn spec_of_lookup() {
    let specs = vec![
        spec("A", vec!["cap_a"], vec![]),
    ];
    
    let coord = DependencyCoordinator::new(specs);
    
    let spec_a = coord.spec_of("A").unwrap();
    assert_eq!(spec_a.id, "A");
    assert_eq!(spec_a.provides.len(), 1);
    
    // 不存在的插件
    assert!(coord.spec_of("X").is_none());
}
