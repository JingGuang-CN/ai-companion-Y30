use std::collections::HashSet;
use yoruprism_core::seams::coordinator::{
    Capability, DependencyCoordinator, PluginSpec, ResolveError,
};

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
    let _specs = vec![
        spec("A", vec![], vec!["cap_b"]),
        spec("B", vec!["cap_b"], vec!["cap_a"]),
    ];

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

    assert_eq!(order1, order2);
}

#[test]
fn topo_order_optional_missing_no_block() {
    let specs = vec![PluginSpec {
        id: "B".into(),
        provides: vec![],
        requires: vec![],
        optional: vec![Capability("cap_x".into())],
        after: vec![],
    }];

    let coord = DependencyCoordinator::new(specs);
    let order = coord.topo_order().unwrap();

    assert!(order.contains(&"B".to_string()));
}

#[test]
fn topo_order_optional_present_affects_order() {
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

    assert!(
        pos_a < pos_b,
        "A should come before B when B optionally depends on A"
    );
}

#[test]
fn topo_order_after_pure_ordering() {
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

    assert!(
        pos_a < pos_b,
        "A should come before B due to 'after' constraint"
    );
}

#[test]
fn readiness_all_provided() {
    let specs = vec![
        spec("A", vec!["cap_a"], vec![]),
        spec("B", vec!["cap_b"], vec!["cap_a"]),
    ];

    let coord = DependencyCoordinator::new(specs);

    let mut provided = HashSet::new();
    provided.insert(Capability("cap_a".into()));
    provided.insert(Capability("cap_b".into()));

    let readiness = coord.readiness(&provided);

    for r in readiness {
        assert!(
            r.missing.is_empty(),
            "Plugin {} should be ready, but missing {:?}",
            r.plugin_id,
            r.missing
        );
    }
}

#[test]
fn readiness_missing_dependency() {
    let specs = vec![spec("A", vec![], vec![]), spec("B", vec![], vec!["cap_a"])];

    let coord = DependencyCoordinator::new(specs);

    let provided = HashSet::new();

    let readiness = coord.readiness(&provided);

    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert_eq!(b_readiness.missing.len(), 1);
    assert_eq!(b_readiness.missing[0], Capability("cap_a".into()));
}

#[test]
fn readiness_optional_missing_still_ready() {
    let specs = vec![PluginSpec {
        id: "B".into(),
        provides: vec![],
        requires: vec![],
        optional: vec![Capability("cap_x".into())],
        after: vec![],
    }];

    let coord = DependencyCoordinator::new(specs);

    let provided = HashSet::new();

    let readiness = coord.readiness(&provided);

    let b_readiness = readiness.iter().find(|r| r.plugin_id == "B").unwrap();
    assert!(
        b_readiness.missing.is_empty(),
        "B should be ready even if optional dependency is missing"
    );
}

#[test]
fn spec_of_lookup() {
    let specs = vec![spec("A", vec!["cap_a"], vec![])];

    let coord = DependencyCoordinator::new(specs);

    let spec_a = coord.spec_of("A").unwrap();
    assert_eq!(spec_a.id, "A");
    assert_eq!(spec_a.provides.len(), 1);

    assert!(coord.spec_of("X").is_none());
}
