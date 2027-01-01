//! 扩展管线测试：内容动作提交、确定性排序、冲突诊断、运行期揭膜

use y30_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, ExtensionPipeline, Operation, Phase,
};
use y30_core::seams::identity::ActivationId;

fn action(target: &str, op: Operation, plugin: &str, priority: i32) -> ContentAction {
    ContentAction {
        target: target.into(),
        operation: op,
        content: ContentNode::Text("test".into()),
        phase: Phase::AfterRender,
        priority,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: plugin.into(),
        sequence: 0, // 由 submit 分配
    }
}

#[test]
fn pipeline_submit_assigns_sequence() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    let a1 = pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-a", 10));
    let a2 = pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-b", 20));
    
    // sequence 递增
    assert_eq!(a1.sequence, 0);
    assert_eq!(a2.sequence, 1);
    assert_eq!(pipeline.len(), 2);
}

#[test]
fn pipeline_resolve_deterministic_order() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // 提交多个动作，优先级和插件名不同
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-b", 10));
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-a", 10));
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-c", 20));
    
    let resolved = pipeline.resolve("chat.message");
    
    // 排序规则：phase → priority(高优先) → plugin_id → sequence
    // 这里 phase 都是 AfterRender，priority 20 > 10，所以 plugin-c 排第一
    // plugin-a 和 plugin-b 优先级相同，按 plugin_id 排序：a < b
    assert_eq!(resolved.ordered.len(), 3);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-c");
    assert_eq!(resolved.ordered[1].source_plugin, "plugin-a");
    assert_eq!(resolved.ordered[2].source_plugin, "plugin-b");
}

#[test]
fn pipeline_conflict_replace_vs_replace() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // 两个插件都 Replace 同一目标 → 冲突
    pipeline.submit(owner, action("chat.message", Operation::Replace, "plugin-a", 10));
    pipeline.submit(owner, action("chat.message", Operation::Replace, "plugin-b", 10));
    
    let resolved = pipeline.resolve("chat.message");
    
    // 应该诊断出冲突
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
    
    // Replace（独占写）vs Append → 冲突
    pipeline.submit(owner, action("chat.message", Operation::Replace, "plugin-a", 10));
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-b", 10));
    
    let resolved = pipeline.resolve("chat.message");
    
    // 应该诊断出冲突（独占写者 vs 非 Observe）
    assert_eq!(resolved.conflicts.len(), 1);
}

#[test]
fn pipeline_no_conflict_append_vs_prepend() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // Append 和 Prepend 都是累积操作，不冲突
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-a", 10));
    pipeline.submit(owner, action("chat.message", Operation::Prepend, "plugin-b", 10));
    
    let resolved = pipeline.resolve("chat.message");
    
    // 无冲突
    assert!(resolved.conflicts.is_empty());
}

#[test]
fn pipeline_no_conflict_observe_vs_any() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // Observe 只监听，不与任何操作冲突
    pipeline.submit(owner, action("chat.message", Operation::Observe, "plugin-a", 10));
    pipeline.submit(owner, action("chat.message", Operation::Replace, "plugin-b", 10));
    
    let resolved = pipeline.resolve("chat.message");
    
    // Observe 不与 Replace 冲突
    assert!(resolved.conflicts.is_empty());
}

#[test]
fn pipeline_conflict_veto_vs_any() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // Veto 与任何操作并存都冲突
    pipeline.submit(owner, action("chat.message", Operation::Veto, "plugin-a", 10));
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-b", 10));
    
    let resolved = pipeline.resolve("chat.message");
    
    // Veto 与 Append 冲突
    assert_eq!(resolved.conflicts.len(), 1);
}

#[test]
fn pipeline_revert_one() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    let a1 = pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-a", 10));
    let a2 = pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-b", 20));
    
    assert_eq!(pipeline.len(), 2);
    
    // 逆序揭掉最近一条
    let reverted = pipeline.revert_one(owner).unwrap();
    assert_eq!(reverted.sequence, a2.sequence);
    assert_eq!(pipeline.len(), 1);
    
    // 再揭掉一条
    let reverted = pipeline.revert_one(owner).unwrap();
    assert_eq!(reverted.sequence, a1.sequence);
    assert_eq!(pipeline.len(), 0);
    
    // 无可揭膜
    assert!(pipeline.revert_one(owner).is_none());
}

#[test]
fn pipeline_dispose_owner() {
    let mut pipeline = ExtensionPipeline::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);
    
    pipeline.submit(owner_a, action("chat.message", Operation::Append, "plugin-a", 10));
    pipeline.submit(owner_a, action("chat.message", Operation::Append, "plugin-a", 20));
    pipeline.submit(owner_b, action("chat.message", Operation::Append, "plugin-b", 30));
    
    assert_eq!(pipeline.len(), 3);
    
    // 揭掉 owner_a 的全部
    let released = pipeline.dispose_owner(owner_a);
    assert_eq!(released, 2);
    assert_eq!(pipeline.len(), 1);
    
    // owner_b 的仍在
    let resolved = pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-b");
}

#[test]
fn pipeline_submit_bound_and_revert_binding() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // 绑定到 message-123
    pipeline.submit_bound(owner, "msg-123", action("chat.message", Operation::Append, "plugin-a", 10));
    pipeline.submit_bound(owner, "msg-123", action("chat.message", Operation::Append, "plugin-b", 20));
    pipeline.submit_bound(owner, "msg-456", action("chat.message", Operation::Append, "plugin-c", 30));
    
    assert_eq!(pipeline.len(), 3);
    assert_eq!(pipeline.binding_len("msg-123"), 2);
    assert_eq!(pipeline.binding_len("msg-456"), 1);
    
    // 按绑定键回收
    let released = pipeline.revert_binding("msg-123");
    assert_eq!(released, 2);
    assert_eq!(pipeline.len(), 1);
    assert_eq!(pipeline.binding_len("msg-123"), 0);
    
    // msg-456 不受影响
    assert_eq!(pipeline.binding_len("msg-456"), 1);
}

#[test]
fn pipeline_permanent_not_disposed_by_owner() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // 提交常驻动作
    pipeline.submit_permanent(action("chat.message", Operation::Append, "host-default", 0));
    
    // 提交普通动作
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-a", 10));
    
    assert_eq!(pipeline.len(), 2);
    assert_eq!(pipeline.permanent_len(), 1);
    
    // dispose_owner 只回收普通动作，不回收常驻
    let released = pipeline.dispose_owner(owner);
    assert_eq!(released, 1);
    assert_eq!(pipeline.permanent_len(), 1);
    
    // clear_permanent 清空常驻
    let cleared = pipeline.clear_permanent();
    assert_eq!(cleared, 1);
    assert_eq!(pipeline.permanent_len(), 0);
}

#[test]
fn pipeline_resolve_only_target() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-a", 10));
    pipeline.submit(owner, action("sidebar.entry", Operation::Append, "plugin-b", 20));
    
    // 只解析 chat.message
    let resolved = pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-a");
    
    // 只解析 sidebar.entry
    let resolved = pipeline.resolve("sidebar.entry");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "plugin-b");
}

#[test]
fn pipeline_phase_ordering() {
    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);
    
    // 不同 phase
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
    
    // 排序：BeforeRender < AfterRender < OnAction
    assert_eq!(resolved.ordered[0].phase, Phase::BeforeRender);
    assert_eq!(resolved.ordered[1].phase, Phase::AfterRender);
    assert_eq!(resolved.ordered[2].phase, Phase::OnAction);
}

// ── 三个修复的回归测试 ────────────────────────────────────────────────

/// 漏洞一回归：pause（挂起）在 ExtensionPipeline 中必须真正生效。
/// 挂起激活的内容动作应在 resolve 中被隐藏（不释放），resume 后恢复。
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

    // 正常：两个都在解析结果里。
    assert_eq!(pipeline.resolve("chat.message").ordered.len(), 2);

    // 挂起 A：A 的动作被隐藏（只隐藏、不释放），B 仍在。
    paused.borrow_mut().insert(a);
    let res = pipeline.resolve("chat.message");
    assert_eq!(res.ordered.len(), 1);
    assert_eq!(res.ordered[0].source_plugin, "plugin-b");

    // resume 后恢复可见（隐藏不是释放）。
    paused.borrow_mut().remove(&a);
    assert_eq!(pipeline.resolve("chat.message").ordered.len(), 2);
}

/// 漏洞二回归（句柄丢失）：revert_binding 提前回收过的序号，不能反过来
/// 让 dispose_owner **中途夭折** —— 否则该属主剩余动作永远揭不掉。
#[test]
fn pipeline_revert_binding_then_dispose_owner_reverts_rest() {
    let owner = ActivationId(1);
    let mut pipeline = ExtensionPipeline::new();

    pipeline.submit(owner, action("chat.message", Operation::Append, "a1", 10));
    pipeline.submit_bound(owner, "msg-1", action("chat.message", Operation::Append, "bound", 10));

    assert_eq!(pipeline.len(), 2);

    // 绑定键回收：只收回 bound，a1 保留。
    assert_eq!(pipeline.revert_binding("msg-1"), 1);
    assert_eq!(pipeline.len(), 1);

    // 之后再 dispose_owner：a1 必须仍被揭掉（旧实现会因陈旧序号提前返回 None，残留 a1）。
    assert_eq!(pipeline.dispose_owner(owner), 1);
    assert_eq!(pipeline.len(), 0);
    assert!(pipeline.resolve("chat.message").ordered.is_empty());
}

/// 漏洞三回归（permanent 悬垂）：声明 Permanent 的动作经 submit/submit_bound
/// 提交也必须进常驻载体（单一真源），不再被 dispose_owner 顺手揭掉 ——
/// 声明的生命周期与实际回收行为不再脱节。
#[test]
fn pipeline_permanent_lifetime_via_submit_stays_host_resident() {
    let owner = ActivationId(1);
    let mut pipeline = ExtensionPipeline::new();

    let mut perm = action("chat.message", Operation::Append, "host-meta", 0);
    perm.lifetime = ExtensionLifetime::Permanent;
    pipeline.submit(owner, perm);
    pipeline.submit(owner, action("chat.message", Operation::Append, "plugin-a", 10));

    assert_eq!(pipeline.permanent_len(), 1);
    assert_eq!(pipeline.len(), 2);

    // dispose_owner 只揭普通动作，常驻载体仍在。
    assert_eq!(pipeline.dispose_owner(owner), 1);
    assert_eq!(pipeline.permanent_len(), 1);

    let resolved = pipeline.resolve("chat.message");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "host-meta");
}

/// 漏洞三补充：submit_permanent 强制生命周期为 Permanent，不允许
/// Temporary/SemiPermanent 反向漂移进常驻载体。
#[test]
fn pipeline_submit_permanent_enforces_lifetime() {
    let mut pipeline = ExtensionPipeline::new();
    let mut a = action("chat.message", Operation::Append, "x", 0);
    a.lifetime = ExtensionLifetime::Temporary;

    let returned = pipeline.submit_permanent(a);
    assert_eq!(returned.lifetime, ExtensionLifetime::Permanent);
    assert_eq!(pipeline.permanent_len(), 1);
}
