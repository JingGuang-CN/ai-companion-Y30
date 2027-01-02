use yoruprism_core::seams::extend::{LayoutPriority, LayoutRequest, Region};
use yoruprism_core::seams::identity::ActivationId;
use yoruprism_core::seams::layout::LayoutCoordinator;

fn layout_req(region: Region, priority: LayoutPriority) -> LayoutRequest {
    LayoutRequest {
        target: "workspace.root".into(),
        region,
        preferred_size: 200,
        min_size: 100,
        max_size: 400,
        owner: ActivationId(0),
        sequence: 0,
        priority,
    }
}

#[test]
fn layout_first_come_first_served_same_priority() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));

    coord.claim(owner_b, layout_req(Region::Left, LayoutPriority::Plugin));

    let adjudication = coord.adjudicate();

    assert_eq!(adjudication.winners.len(), 1);
    assert_eq!(adjudication.winners[0].owner, owner_a);

    assert_eq!(adjudication.yielded.len(), 1);
    assert_eq!(adjudication.yielded[0].0.owner, owner_b);
    assert_eq!(adjudication.yielded[0].1.owner, owner_a);
}

#[test]
fn layout_high_priority_wins() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));

    coord.claim(owner_b, layout_req(Region::Left, LayoutPriority::User));

    let adjudication = coord.adjudicate();

    assert_eq!(adjudication.winners.len(), 1);
    assert_eq!(adjudication.winners[0].owner, owner_b);

    assert_eq!(adjudication.yielded.len(), 1);
    assert_eq!(adjudication.yielded[0].0.owner, owner_a);
    assert_eq!(adjudication.yielded[0].1.owner, owner_b);
}

#[test]
fn layout_different_regions_independent() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));

    coord.claim(owner_b, layout_req(Region::Right, LayoutPriority::Plugin));

    let adjudication = coord.adjudicate();

    assert_eq!(adjudication.winners.len(), 2);
    assert!(adjudication.yielded.is_empty());

    assert_eq!(adjudication.winners[0].region, Region::Left);
    assert_eq!(adjudication.winners[1].region, Region::Right);
}

#[test]
fn layout_dispose_owner_releases_region() {
    let mut coord = LayoutCoordinator::new();
    let owner_a = ActivationId(1);
    let owner_b = ActivationId(2);

    coord.claim(owner_a, layout_req(Region::Left, LayoutPriority::Plugin));
    coord.claim(owner_b, layout_req(Region::Left, LayoutPriority::Plugin));

    let adjudication1 = coord.adjudicate();
    assert_eq!(adjudication1.winners[0].owner, owner_a);

    let released = coord.dispose_owner(owner_a);
    assert_eq!(released, 1);

    let adjudication2 = coord.adjudicate();
    assert_eq!(adjudication2.winners.len(), 1);
    assert_eq!(adjudication2.winners[0].owner, owner_b);
    assert!(adjudication2.yielded.is_empty());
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

    coord.claim(
        ActivationId(1),
        layout_req(Region::Left, LayoutPriority::HostDefault),
    );
    coord.claim(
        ActivationId(2),
        layout_req(Region::Left, LayoutPriority::Plugin),
    );
    coord.claim(
        ActivationId(3),
        layout_req(Region::Left, LayoutPriority::User),
    );

    let adjudication = coord.adjudicate();

    assert_eq!(adjudication.winners[0].owner, ActivationId(3));

    assert_eq!(adjudication.yielded.len(), 2);
}

#[test]
fn layout_region_rank_order() {
    let mut coord = LayoutCoordinator::new();

    coord.claim(
        ActivationId(4),
        layout_req(Region::Underlay, LayoutPriority::Plugin),
    );
    coord.claim(
        ActivationId(1),
        layout_req(Region::Left, LayoutPriority::Plugin),
    );
    coord.claim(
        ActivationId(3),
        layout_req(Region::Top, LayoutPriority::Plugin),
    );
    coord.claim(
        ActivationId(2),
        layout_req(Region::Right, LayoutPriority::Plugin),
    );
    coord.claim(
        ActivationId(5),
        layout_req(Region::Bottom, LayoutPriority::Plugin),
    );

    let adjudication = coord.adjudicate();

    assert_eq!(adjudication.winners[0].region, Region::Left);
    assert_eq!(adjudication.winners[1].region, Region::Right);
    assert_eq!(adjudication.winners[2].region, Region::Top);
    assert_eq!(adjudication.winners[3].region, Region::Bottom);
    assert_eq!(adjudication.winners[4].region, Region::Underlay);
}

#[test]
fn layout_len_tracking() {
    let mut coord = LayoutCoordinator::new();

    assert_eq!(coord.len(), 0);
    assert!(coord.is_empty());

    coord.claim(
        ActivationId(1),
        layout_req(Region::Left, LayoutPriority::Plugin),
    );
    coord.claim(
        ActivationId(2),
        layout_req(Region::Right, LayoutPriority::Plugin),
    );

    assert_eq!(coord.len(), 2);
    assert!(!coord.is_empty());

    coord.dispose_owner(ActivationId(1));
    assert_eq!(coord.len(), 1);
}
