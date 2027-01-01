//! 布局协调器测试：区域仲裁、优先级抢占、确定性输出

use y30_core::seams::extend::{LayoutPriority, LayoutRequest, Region};
use y30_core::seams::identity::ActivationId;
use y30_core::seams::layout::LayoutCoordinator;

fn layout_req(region: Region, priority: LayoutPriority) -> LayoutRequest {
    LayoutRequest {
        target: "workspace.root".into(),
        region,
        preferred_size: 200,
        min_size: 100,
        max_size: 400,
        owner: ActivationId(0), // 由 claim 覆盖
        sequence: 0,            // 由 claim 分配
        priority,
    }
}

#[test]
fn layout_first_come_first_served_same_priority() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);
    
    // A 先请求 Left
    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));
    
    // B 后请求 Left（同优先级）
    coord.claim(owner_b, layout_req(Region::Left, LayoutPriority::Plugin));
    
    let adj = coord.adjudicate();
    
    // A 胜出（先到先得）
    assert_eq!(adj.winners.len(), 1);
    assert_eq!(adj.winners[0].owner, owner_a);
    
    // B 被碾压
    assert_eq!(adj.yielded.len(), 1);
    assert_eq!(adj.yielded[0].0.owner, owner_b); // 失败者
    assert_eq!(adj.yielded[0].1.owner, owner_a); // 胜者
}

#[test]
fn layout_high_priority_wins() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);
    
    // A 先请求 Left，优先级 Plugin
    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));
    
    // B 后请求 Left，优先级 User（更高）
    coord.claim(owner_b, layout_req(Region::Left, LayoutPriority::User));
    
    let adj = coord.adjudicate();
    
    // B 胜出（高优先级抢占）
    assert_eq!(adj.winners.len(), 1);
    assert_eq!(adj.winners[0].owner, owner_b);
    
    // A 被碾压
    assert_eq!(adj.yielded.len(), 1);
    assert_eq!(adj.yielded[0].0.owner, owner_a); // 失败者
    assert_eq!(adj.yielded[0].1.owner, owner_b); // 胜者
}

#[test]
fn layout_different_regions_independent() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);
    
    // A 请求 Left
    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));
    
    // B 请求 Right（不同区域）
    coord.claim(owner_b, layout_req(Region::Right, LayoutPriority::Plugin));
    
    let adj = coord.adjudicate();
    
    // 各自胜出
    assert_eq!(adj.winners.len(), 2);
    assert!(adj.yielded.is_empty());
    
    // 按区域固定顺序输出：Left < Right
    assert_eq!(adj.winners[0].region, Region::Left);
    assert_eq!(adj.winners[1].region, Region::Right);
}

#[test]
fn layout_dispose_owner_releases_region() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);
    
    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));
    coord.claim(owner_b, layout_req(Region::Left, LayoutPriority::Plugin));
    
    // A 胜出
    let adj1 = coord.adjudicate();
    assert_eq!(adj1.winners[0].owner, owner_a);
    
    // A 停用
    let released = coord.dispose_owner(owner_a);
    assert_eq!(released, 1);
    
    // B 自动成为胜者
    let adj2 = coord.adjudicate();
    assert_eq!(adj2.winners.len(), 1);
    assert_eq!(adj2.winners[0].owner, owner_b);
    assert!(adj2.yielded.is_empty());
}

#[test]
fn layout_dispose_owner_idempotent() {
    let mut coord = LayoutCoordinator::new();
    let owner = ActivationId(1);
    
    coord.claim(owner, layout_req(Region::Left, LayoutPriority::Plugin));
    
    let released1 = coord.dispose_owner(owner);
    assert_eq!(released1, 1);
    
    let released2 = coord.dispose_owner(owner);
    assert_eq!(released2, 0);
}

#[test]
fn layout_priority_order() {
    // User > Plugin > HostDefault
    let mut coord = LayoutCoordinator::new();
    
    coord.claim(ActivationId(1), layout_req(Region::Left, LayoutPriority::HostDefault));
    coord.claim(ActivationId(2), layout_req(Region::Left, LayoutPriority::Plugin));
    coord.claim(ActivationId(3), layout_req(Region::Left, LayoutPriority::User));
    
    let adj = coord.adjudicate();
    
    // User 优先级最高，胜出
    assert_eq!(adj.winners[0].owner, ActivationId(3));
    
    // 其他两个被碾压
    assert_eq!(adj.yielded.len(), 2);
}

#[test]
fn layout_region_rank_order() {
    let mut coord = LayoutCoordinator::new();
    
    // 按不同顺序提交
    coord.claim(ActivationId(4), layout_req(Region::Underlay, LayoutPriority::Plugin));
    coord.claim(ActivationId(1), layout_req(Region::Left, LayoutPriority::Plugin));
    coord.claim(ActivationId(3), layout_req(Region::Top, LayoutPriority::Plugin));
    coord.claim(ActivationId(2), layout_req(Region::Right, LayoutPriority::Plugin));
    coord.claim(ActivationId(5), layout_req(Region::Bottom, LayoutPriority::Plugin));
    
    let adj = coord.adjudicate();
    
    // 输出按区域固定顺序：Left → Right → Top → Bottom → Underlay
    assert_eq!(adj.winners[0].region, Region::Left);
    assert_eq!(adj.winners[1].region, Region::Right);
    assert_eq!(adj.winners[2].region, Region::Top);
    assert_eq!(adj.winners[3].region, Region::Bottom);
    assert_eq!(adj.winners[4].region, Region::Underlay);
}

#[test]
fn layout_len_tracking() {
    let mut coord = LayoutCoordinator::new();
    
    assert_eq!(coord.len(), 0);
    assert!(coord.is_empty());
    
    coord.claim(ActivationId(1), layout_req(Region::Left, LayoutPriority::Plugin));
    coord.claim(ActivationId(2), layout_req(Region::Right, LayoutPriority::Plugin));
    
    assert_eq!(coord.len(), 2);
    assert!(!coord.is_empty());
    
    coord.dispose_owner(ActivationId(1));
    assert_eq!(coord.len(), 1);
}
