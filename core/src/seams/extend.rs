//! Orders extension contributions and tracks their ownership and lifetime.

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use crate::seams::identity::ActivationId;

pub type TargetId = String;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Operation {
    Append,
    Prepend,
    Replace,
    Wrap,
    Transform,
    Observe,
    Veto,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Phase {
    BeforeRender,
    AfterRender,
    OnAction,
}

impl Phase {
    fn rank(&self) -> u8 {
        match self {
            Self::BeforeRender => 0,
            Self::AfterRender => 1,
            Self::OnAction => 2,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ExtensionLifetime {
    Permanent,
    SemiPermanent,
    Temporary,
}

#[derive(Debug, Clone, PartialEq)]
pub enum ContentNode {
    Text(String),
    Markdown(String),
    HtmlFragment(String),
    IframePanel(String),
    Image(String),
    Video(String),
    AudioControl(String),
    Button { label: String, action: String },
    DataView(String),
    Custom { name: String, payload: String },
}

#[derive(Debug, Clone, PartialEq)]
pub struct ContentAction {
    pub target: TargetId,
    pub operation: Operation,
    pub content: ContentNode,
    pub phase: Phase,
    pub priority: i32,
    pub lifetime: ExtensionLifetime,
    pub source_plugin: String,
    pub sequence: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Conflict {
    pub target: TargetId,
    pub operation: Operation,
    pub left: String,
    pub right: String,
}

pub trait Director {
    fn decide(
        &self,
        target: &str,
        ordered: Vec<ContentAction>,
        conflicts: &[Conflict],
    ) -> Vec<ContentAction>;
}

pub struct NoDirector;

impl Director for NoDirector {
    fn decide(
        &self,
        _target: &str,
        ordered: Vec<ContentAction>,
        _conflicts: &[Conflict],
    ) -> Vec<ContentAction> {
        ordered
    }
}

#[derive(Debug, Default)]
pub struct ExtensionPipeline {
    actions: Vec<ContentAction>,
    by_owner: HashMap<ActivationId, Vec<u64>>,
    by_binding: HashMap<String, Vec<u64>>,
    permanent: Vec<ContentAction>,
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
    next_sequence: u64,
}

#[derive(Debug, Default)]
pub struct Resolved {
    pub ordered: Vec<ContentAction>,
    pub conflicts: Vec<Conflict>,
}

impl ExtensionPipeline {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_paused_owners(paused: Rc<RefCell<HashSet<ActivationId>>>) -> Self {
        Self {
            actions: Vec::new(),
            by_owner: HashMap::new(),
            by_binding: HashMap::new(),
            permanent: Vec::new(),
            paused_owners: paused,
            next_sequence: 0,
        }
    }

    pub fn submit(&mut self, owner: ActivationId, action: ContentAction) -> ContentAction {
        if action.lifetime == ExtensionLifetime::Permanent {
            return self.submit_permanent(action);
        }
        self.submit_owned(owner, action)
    }

    pub fn revert_one(&mut self, owner: ActivationId) -> Option<ContentAction> {
        loop {
            let sequence = self.by_owner.get_mut(&owner)?.pop()?;
            if let Some(action) = self.remove_seq(sequence) {
                return Some(action);
            }
        }
    }

    pub fn dispose_owner(&mut self, owner: ActivationId) -> usize {
        let mut reverted = 0;
        while self.revert_one(owner).is_some() {
            reverted += 1;
        }
        reverted
    }

    pub fn submit_bound(
        &mut self,
        owner: ActivationId,
        binding: impl Into<String>,
        action: ContentAction,
    ) -> ContentAction {
        if action.lifetime == ExtensionLifetime::Permanent {
            return self.submit_permanent(action);
        }
        let binding = binding.into();
        let mut action = action;
        action.sequence = self.next_sequence;
        self.next_sequence += 1;
        self.actions.push(action.clone());
        self.by_owner
            .entry(owner)
            .or_default()
            .push(action.sequence);
        self.by_binding
            .entry(binding)
            .or_default()
            .push(action.sequence);
        action
    }

    pub fn revert_binding(&mut self, binding: &str) -> usize {
        let mut reverted = 0;
        while let Some(sequence) = self
            .by_binding
            .get_mut(binding)
            .and_then(|sequences| sequences.pop())
        {
            if self.remove_seq(sequence).is_some() {
                reverted += 1;
            }
        }
        reverted
    }

    pub fn binding_len(&self, binding: &str) -> usize {
        self.by_binding
            .get(binding)
            .map_or(0, |sequences| sequences.len())
    }

    pub fn submit_permanent(&mut self, mut action: ContentAction) -> ContentAction {
        action.lifetime = ExtensionLifetime::Permanent;
        action.sequence = self.next_sequence;
        self.next_sequence += 1;
        self.permanent.push(action.clone());
        action
    }

    pub fn clear_permanent(&mut self) -> usize {
        let count = self.permanent.len();
        self.permanent.clear();
        count
    }

    pub fn permanent_len(&self) -> usize {
        self.permanent.len()
    }

    fn submit_owned(&mut self, owner: ActivationId, mut action: ContentAction) -> ContentAction {
        action.sequence = self.next_sequence;
        self.next_sequence += 1;
        self.actions.push(action.clone());
        self.by_owner
            .entry(owner)
            .or_default()
            .push(action.sequence);
        action
    }

    fn remove_seq(&mut self, sequence: u64) -> Option<ContentAction> {
        let index = self
            .actions
            .iter()
            .position(|action| action.sequence == sequence)?;
        let removed = self.actions.remove(index);
        for list in self.by_owner.values_mut() {
            list.retain(|&entry| entry != sequence);
        }
        Some(removed)
    }

    pub fn resolve(&self, target: &str) -> Resolved {
        let paused_sequences: HashSet<u64> = {
            let paused = self.paused_owners.borrow();
            self.by_owner
                .iter()
                .filter(|(owner, _)| paused.contains(owner))
                .flat_map(|(_, sequences)| sequences.iter().copied())
                .collect()
        };
        let mut on_target: Vec<&ContentAction> = self
            .actions
            .iter()
            .filter(|action| {
                action.target == target && !paused_sequences.contains(&action.sequence)
            })
            .chain(
                self.permanent
                    .iter()
                    .filter(|action| action.target == target),
            )
            .collect();

        on_target.sort_by_key(|action| {
            (
                action.phase.rank(),
                std::cmp::Reverse(action.priority),
                action.source_plugin.clone(),
                action.sequence,
            )
        });

        let conflicts = self.detect_conflicts(target, &on_target);
        Resolved {
            ordered: on_target.into_iter().cloned().collect(),
            conflicts,
        }
    }

    fn detect_conflicts(&self, target: &str, actions: &[&ContentAction]) -> Vec<Conflict> {
        fn is_single_write(op: Operation) -> bool {
            matches!(
                op,
                Operation::Replace | Operation::Wrap | Operation::Transform
            )
        }
        let mut conflicts = Vec::new();
        for (index, action) in actions.iter().enumerate() {
            for other in actions.iter().skip(index + 1) {
                let hostile = match (action.operation, other.operation) {
                    (Operation::Veto, _) | (_, Operation::Veto) => true,
                    (left_op, right_op) => {
                        (is_single_write(left_op) && right_op != Operation::Observe)
                            || (is_single_write(right_op) && left_op != Operation::Observe)
                    }
                };
                if hostile {
                    conflicts.push(Conflict {
                        target: target.to_string(),
                        operation: action.operation,
                        left: action.source_plugin.clone(),
                        right: other.source_plugin.clone(),
                    });
                }
            }
        }
        conflicts
    }

    pub fn resolve_directed(&self, target: &str, director: &dyn Director) -> Resolved {
        let mut resolved = self.resolve(target);
        resolved.ordered = director.decide(target, resolved.ordered.clone(), &resolved.conflicts);
        resolved
    }

    pub fn len(&self) -> usize {
        self.actions.len() + self.permanent.len()
    }

    pub fn is_empty(&self) -> bool {
        self.actions.is_empty() && self.permanent.is_empty()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LayoutRequest {
    pub target: TargetId,
    pub region: Region,
    pub preferred_size: u32,
    pub min_size: u32,
    pub max_size: u32,
    pub owner: ActivationId,
    pub sequence: u64,
    pub priority: LayoutPriority,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
pub enum LayoutPriority {
    HostDefault,
    #[default]
    Plugin,
    User,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Region {
    Left,
    Right,
    Top,
    Bottom,
    Underlay,
}
