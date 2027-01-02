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
    seq: u64,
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
            seq: 0,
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
            let seq = self.by_owner.get_mut(&owner)?.pop()?;
            if let Some(a) = self.remove_seq(seq) {
                return Some(a);
            }
        }
    }

    pub fn dispose_owner(&mut self, owner: ActivationId) -> usize {
        let mut out = 0;
        while self.revert_one(owner).is_some() {
            out += 1;
        }
        out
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
        action.sequence = self.seq;
        self.seq += 1;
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
        let mut out = 0;
        while let Some(seq) = self.by_binding.get_mut(binding).and_then(|v| v.pop()) {
            if self.remove_seq(seq).is_some() {
                out += 1;
            }
        }
        out
    }

    pub fn binding_len(&self, binding: &str) -> usize {
        self.by_binding.get(binding).map_or(0, |v| v.len())
    }

    pub fn submit_permanent(&mut self, mut action: ContentAction) -> ContentAction {
        action.lifetime = ExtensionLifetime::Permanent;
        action.sequence = self.seq;
        self.seq += 1;
        self.permanent.push(action.clone());
        action
    }

    pub fn clear_permanent(&mut self) -> usize {
        let n = self.permanent.len();
        self.permanent.clear();
        n
    }

    pub fn permanent_len(&self) -> usize {
        self.permanent.len()
    }

    fn submit_owned(&mut self, owner: ActivationId, mut action: ContentAction) -> ContentAction {
        action.sequence = self.seq;
        self.seq += 1;
        self.actions.push(action.clone());
        self.by_owner
            .entry(owner)
            .or_default()
            .push(action.sequence);
        action
    }

    fn remove_seq(&mut self, seq: u64) -> Option<ContentAction> {
        let pos = self.actions.iter().position(|a| a.sequence == seq)?;
        let removed = self.actions.remove(pos);
        for list in self.by_owner.values_mut() {
            list.retain(|&s| s != seq);
        }
        Some(removed)
    }

    pub fn resolve(&self, target: &str) -> Resolved {
        let paused_seqs: HashSet<u64> = {
            let paused = self.paused_owners.borrow();
            self.by_owner
                .iter()
                .filter(|(owner, _)| paused.contains(owner))
                .flat_map(|(_, seqs)| seqs.iter().copied())
                .collect()
        };
        let mut on_target: Vec<&ContentAction> = self
            .actions
            .iter()
            .filter(|a| a.target == target && !paused_seqs.contains(&a.sequence))
            .chain(self.permanent.iter().filter(|a| a.target == target))
            .collect();

        on_target.sort_by_key(|a| {
            (
                a.phase.rank(),
                std::cmp::Reverse(a.priority),
                a.source_plugin.clone(),
                a.sequence,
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
        let mut out = Vec::new();
        for (i, a) in actions.iter().enumerate() {
            for b in actions.iter().skip(i + 1) {
                let hostile = match (a.operation, b.operation) {
                    (Operation::Veto, _) | (_, Operation::Veto) => true,
                    (la, lb) => {
                        (is_single_write(la) && lb != Operation::Observe)
                            || (is_single_write(lb) && la != Operation::Observe)
                    }
                };
                if hostile {
                    out.push(Conflict {
                        target: target.to_string(),
                        operation: a.operation,
                        left: a.source_plugin.clone(),
                        right: b.source_plugin.clone(),
                    });
                }
            }
        }
        out
    }

    pub fn resolve_directed(&self, target: &str, director: &dyn Director) -> Resolved {
        let mut r = self.resolve(target);
        r.ordered = director.decide(target, r.ordered.clone(), &r.conflicts);
        r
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum LayoutPriority {
    HostDefault,
    Plugin,
    User,
}

impl Default for LayoutPriority {
    fn default() -> Self {
        LayoutPriority::Plugin
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Region {
    Left,
    Right,
    Top,
    Bottom,
    Underlay,
}
