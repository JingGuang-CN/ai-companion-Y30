//! Arbitrates layout ownership and priority within named regions.

use std::collections::HashMap;

use crate::seams::extend::{LayoutRequest, Region};
use crate::seams::identity::ActivationId;

#[derive(Debug, Clone, PartialEq)]
pub struct Adjudication {
    pub winners: Vec<LayoutRequest>,
    pub yielded: Vec<(LayoutRequest, LayoutRequest)>,
}

#[derive(Debug, Default)]
pub struct LayoutCoordinator {
    claims: Vec<LayoutRequest>,
    by_owner: HashMap<ActivationId, Vec<u64>>,
    seq: u64,
}

impl LayoutCoordinator {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn claim(&mut self, owner: ActivationId, mut req: LayoutRequest) -> LayoutRequest {
        req.owner = owner;
        req.sequence = self.seq;
        self.seq += 1;
        self.claims.push(req.clone());
        self.by_owner.entry(owner).or_default().push(req.sequence);
        req
    }

    pub fn dispose_owner(&mut self, owner: ActivationId) -> usize {
        let mut released = 0;
        while let Some(seq) = self.by_owner.get_mut(&owner).and_then(|v| v.pop()) {
            if let Some(pos) = self.claims.iter().position(|r| r.sequence == seq) {
                self.claims.remove(pos);
                released += 1;
            }
        }
        released
    }

    pub fn adjudicate(&self) -> Adjudication {
        use std::cmp::Ordering;
        let mut winners: HashMap<Region, LayoutRequest> = HashMap::new();
        let mut yielded: Vec<(LayoutRequest, LayoutRequest)> = Vec::new();
        for req in &self.claims {
            let region = req.region;
            if let Some(existing) = winners.get(&region) {
                let req_wins = match req.priority.cmp(&existing.priority) {
                    Ordering::Greater => true,
                    Ordering::Less => false,
                    Ordering::Equal => req.sequence < existing.sequence,
                };
                if req_wins {
                    yielded.push((existing.clone(), req.clone()));
                    winners.insert(region, req.clone());
                } else {
                    yielded.push((req.clone(), existing.clone()));
                }
            } else {
                winners.insert(region, req.clone());
            }
        }
        let mut winners: Vec<LayoutRequest> = winners.into_values().collect();
        winners.sort_by_key(|r| region_rank(r.region));
        Adjudication { winners, yielded }
    }

    pub fn len(&self) -> usize {
        self.claims.len()
    }

    pub fn is_empty(&self) -> bool {
        self.claims.is_empty()
    }
}

fn region_rank(r: Region) -> u8 {
    match r {
        Region::Left => 0,
        Region::Right => 1,
        Region::Top => 2,
        Region::Bottom => 3,
        Region::Underlay => 4,
    }
}
