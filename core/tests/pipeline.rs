use yoruprism_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, ExtensionPipeline, Operation, Phase,
};
use yoruprism_core::seams::identity::ActivationId;

fn action(target: &str, op: Operation, plugin: &str, priority: i32) -> ContentAction {
    ContentAction {
        target: target.into(),
        operation: op,
        content: ContentNode::Text("test".into()),
        phase: Phase::AfterRender,
        priority,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: plugin.into(),
        sequence: 0,
    }
}

#[test]
fn pipeline_submit_assigns_sequence() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    let a1 = pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );
    let a2 = pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-b", 20),
    );

    assert_eq!(a1.sequence, 0);
    assert_eq!(a2.sequence, 1);
    assert_eq!(pipeline.len(), 2);
}

#[test]
fn pipeline_resolve_deterministic_order() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-b", 10),
    );
    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );
    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-c", 20),
    );

    let resolved = pipeline.resolve("chat.message");

    assert_eq!(resolved.ordered.len(), 3);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-c");
    assert_eq!(resolved.ordered[1].source_plugin, "plugin-a");
    assert_eq!(resolved.ordered[2].source_plugin, "plugin-b");
}

#[test]
fn pipeline_conflict_replace_vs_replace() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        action("chat.message", Operation::Replace, "plugin-a", 10),
    );
    pipeline.submit(
        owner,
        action("chat.message", Operation::Replace, "plugin-b", 10),
    );

    let resolved = pipeline.resolve("chat.message");

    assert_eq!(resolved.conflicts.len(), 1);
    let conflict = &resolved.conflicts[0];
    assert_eq!(conflict.target, "chat.message");
    assert_eq!(conflict.operation, Operation::Replace);
    assert!(
        (conflict.left == "plugin-a" && conflict.right == "plugin-b")
            || (conflict.left == "plugin-b" && conflict.right == "plugin-a")
    );
}

#[test]
fn pipeline_conflict_replace_vs_append() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        action("chat.message", Operation::Replace, "plugin-a", 10),
    );
    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-b", 10),
    );

    let resolved = pipeline.resolve("chat.message");

    assert_eq!(resolved.conflicts.len(), 1);
}

#[test]
fn pipeline_no_conflict_append_vs_prepend() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );
    pipeline.submit(
        owner,
        action("chat.message", Operation::Prepend, "plugin-b", 10),
    );

    let resolved = pipeline.resolve("chat.message");

    assert!(resolved.conflicts.is_empty());
}

#[test]
fn pipeline_no_conflict_observe_vs_any() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        action("chat.message", Operation::Observe, "plugin-a", 10),
    );
    pipeline.submit(
        owner,
        action("chat.message", Operation::Replace, "plugin-b", 10),
    );

    let resolved = pipeline.resolve("chat.message");

    assert!(resolved.conflicts.is_empty());
}

#[test]
fn pipeline_conflict_veto_vs_any() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        action("chat.message", Operation::Veto, "plugin-a", 10),
    );
    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-b", 10),
    );

    let resolved = pipeline.resolve("chat.message");

    assert_eq!(resolved.conflicts.len(), 1);
}

#[test]
fn pipeline_revert_one() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    let a1 = pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );
    let a2 = pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-b", 20),
    );

    assert_eq!(pipeline.len(), 2);

    let reverted = pipeline.revert_one(owner).unwrap();
    assert_eq!(reverted.sequence, a2.sequence);
    assert_eq!(pipeline.len(), 1);

    let reverted = pipeline.revert_one(owner).unwrap();
    assert_eq!(reverted.sequence, a1.sequence);
    assert_eq!(pipeline.len(), 0);

    assert!(pipeline.revert_one(owner).is_none());
}

#[test]
fn pipeline_dispose_owner() {
    let mut pipeline = ExtensionPipeline::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    pipeline.submit(
        owner_a,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );
    pipeline.submit(
        owner_a,
        action("chat.message", Operation::Append, "plugin-a", 20),
    );
    pipeline.submit(
        owner_b,
        action("chat.message", Operation::Append, "plugin-b", 30),
    );

    assert_eq!(pipeline.len(), 3);

    let released = pipeline.dispose_owner(owner_a);
    assert_eq!(released, 2);
    assert_eq!(pipeline.len(), 1);

    let resolved = pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-b");
}

#[test]
fn pipeline_submit_bound_and_revert_binding() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit_bound(
        owner,
        "msg-123",
        action("chat.message", Operation::Append, "plugin-a", 10),
    );
    pipeline.submit_bound(
        owner,
        "msg-123",
        action("chat.message", Operation::Append, "plugin-b", 20),
    );
    pipeline.submit_bound(
        owner,
        "msg-456",
        action("chat.message", Operation::Append, "plugin-c", 30),
    );

    assert_eq!(pipeline.len(), 3);
    assert_eq!(pipeline.binding_len("msg-123"), 2);
    assert_eq!(pipeline.binding_len("msg-456"), 1);

    let released = pipeline.revert_binding("msg-123");
    assert_eq!(released, 2);
    assert_eq!(pipeline.len(), 1);
    assert_eq!(pipeline.binding_len("msg-123"), 0);

    assert_eq!(pipeline.binding_len("msg-456"), 1);
}

#[test]
fn pipeline_permanent_not_disposed_by_owner() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit_permanent(action("chat.message", Operation::Append, "host-default", 0));

    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );

    assert_eq!(pipeline.len(), 2);
    assert_eq!(pipeline.permanent_len(), 1);

    let released = pipeline.dispose_owner(owner);
    assert_eq!(released, 1);
    assert_eq!(pipeline.permanent_len(), 1);

    let cleared = pipeline.clear_permanent();
    assert_eq!(cleared, 1);
    assert_eq!(pipeline.permanent_len(), 0);
}

#[test]
fn pipeline_resolve_only_target() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );
    pipeline.submit(
        owner,
        action("sidebar.entry", Operation::Append, "plugin-b", 20),
    );

    let resolved = pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-a");

    let resolved = pipeline.resolve("sidebar.entry");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-b");
}

#[test]
fn pipeline_phase_ordering() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    let mut a1 = action("chat.message", Operation::Append, "plugin-a", 10);
    a1.phase = Phase::AfterRender;

    let mut a2 = action("chat.message", Operation::Append, "plugin-b", 10);
    a2.phase = Phase::BeforeRender;

    let mut a3 = action("chat.message", Operation::Append, "plugin-c", 10);
    a3.phase = Phase::OnAction;

    pipeline.submit(owner, a1);
    pipeline.submit(owner, a2);
    pipeline.submit(owner, a3);

    let resolved = pipeline.resolve("chat.message");

    assert_eq!(resolved.ordered[0].phase, Phase::BeforeRender);
    assert_eq!(resolved.ordered[1].phase, Phase::AfterRender);
    assert_eq!(resolved.ordered[2].phase, Phase::OnAction);
}

#[test]
fn pipeline_paused_owner_actions_hidden_from_resolve() {
    use std::cell::RefCell;
    use std::collections::HashSet;
    use std::rc::Rc;

    let paused = Rc::new(RefCell::new(HashSet::new()));
    let mut pipeline = ExtensionPipeline::with_paused_owners(Rc::clone(&paused));
    let a = ActivationId(1);
    let b = ActivationId(2);

    pipeline.submit(a, action("chat.message", Operation::Append, "plugin-a", 10));
    pipeline.submit(b, action("chat.message", Operation::Append, "plugin-b", 10));

    assert_eq!(pipeline.resolve("chat.message").ordered.len(), 2);

    paused.borrow_mut().insert(a);
    let res = pipeline.resolve("chat.message");
    assert_eq!(res.ordered.len(), 1);
    assert_eq!(res.ordered[0].source_plugin, "plugin-b");

    paused.borrow_mut().remove(&a);
    assert_eq!(pipeline.resolve("chat.message").ordered.len(), 2);
}

#[test]
fn pipeline_revert_binding_then_dispose_owner_reverts_rest() {
    let owner = ActivationId(1);
    let mut pipeline = ExtensionPipeline::new();

    pipeline.submit(owner, action("chat.message", Operation::Append, "a1", 10));
    pipeline.submit_bound(
        owner,
        "msg-1",
        action("chat.message", Operation::Append, "bound", 10),
    );

    assert_eq!(pipeline.len(), 2);

    assert_eq!(pipeline.revert_binding("msg-1"), 1);
    assert_eq!(pipeline.len(), 1);

    assert_eq!(pipeline.dispose_owner(owner), 1);
    assert_eq!(pipeline.len(), 0);
    assert!(pipeline.resolve("chat.message").ordered.is_empty());
}

#[test]
fn pipeline_permanent_lifetime_via_submit_stays_host_resident() {
    let owner = ActivationId(1);
    let mut pipeline = ExtensionPipeline::new();

    let mut perm = action("chat.message", Operation::Append, "host-meta", 0);
    perm.lifetime = ExtensionLifetime::Permanent;
    pipeline.submit(owner, perm);
    pipeline.submit(
        owner,
        action("chat.message", Operation::Append, "plugin-a", 10),
    );

    assert_eq!(pipeline.permanent_len(), 1);
    assert_eq!(pipeline.len(), 2);

    assert_eq!(pipeline.dispose_owner(owner), 1);
    assert_eq!(pipeline.permanent_len(), 1);

    let resolved = pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "host-meta");
}

#[test]
fn pipeline_submit_permanent_enforces_lifetime() {
    let mut pipeline = ExtensionPipeline::new();
    let mut a = action("chat.message", Operation::Append, "x", 0);
    a.lifetime = ExtensionLifetime::Temporary;

    let returned = pipeline.submit_permanent(a);
    assert_eq!(returned.lifetime, ExtensionLifetime::Permanent);
    assert_eq!(pipeline.permanent_len(), 1);
}
