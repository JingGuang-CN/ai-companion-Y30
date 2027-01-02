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
    next_sequence: u64,
}

impl LayoutCoordinator {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn claim(&mut self, owner: ActivationId, mut request: LayoutRequest) -> LayoutRequest {
        request.owner = owner;
        request.sequence = self.next_sequence;
        self.next_sequence += 1;
        self.claims.push(request.clone());
        self.by_owner
            .entry(owner)
            .or_default()
            .push(request.sequence);
        request
    }

    pub fn dispose_owner(&mut self, owner: ActivationId) -> usize {
        let mut released = 0;
        while let Some(sequence) = self
            .by_owner
            .get_mut(&owner)
            .and_then(|sequences| sequences.pop())
        {
            if let Some(index) = self
                .claims
                .iter()
                .position(|claim| claim.sequence == sequence)
            {
                self.claims.remove(index);
                released += 1;
            }
        }
        released
    }

    pub fn adjudicate(&self) -> Adjudication {
        use std::cmp::Ordering;
        let mut winners: HashMap<Region, LayoutRequest> = HashMap::new();
        let mut yielded: Vec<(LayoutRequest, LayoutRequest)> = Vec::new();
        for request in &self.claims {
            let region = request.region;
            if let Some(existing) = winners.get(&region) {
                let request_wins = match request.priority.cmp(&existing.priority) {
                    Ordering::Greater => true,
                    Ordering::Less => false,
                    Ordering::Equal => request.sequence < existing.sequence,
                };
                if request_wins {
                    yielded.push((existing.clone(), request.clone()));
                    winners.insert(region, request.clone());
                } else {
                    yielded.push((request.clone(), existing.clone()));
                }
            } else {
                winners.insert(region, request.clone());
            }
        }
        let mut winners: Vec<LayoutRequest> = winners.into_values().collect();
        winners.sort_by_key(|request| region_rank(request.region));
        Adjudication { winners, yielded }
    }

    pub fn len(&self) -> usize {
        self.claims.len()
    }

    pub fn is_empty(&self) -> bool {
        self.claims.is_empty()
    }
}

fn region_rank(region: Region) -> u8 {
    match region {
        Region::Left => 0,
        Region::Right => 1,
        Region::Top => 2,
        Region::Bottom => 3,
        Region::Underlay => 4,
    }
}
