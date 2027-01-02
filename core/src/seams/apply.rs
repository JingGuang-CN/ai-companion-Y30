//! Applies resolved extension operations to host content.

use std::collections::HashMap;

use crate::seams::extend::{ContentAction, ContentNode, Operation};

pub type TransformFn = Box<dyn Fn(Vec<ContentNode>) -> Vec<ContentNode>>;

#[derive(Default)]
pub struct TransformRegistry {
    map: HashMap<String, TransformFn>,
}

impl TransformRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(&mut self, name: impl Into<String>, f: TransformFn) {
        self.map.insert(name.into(), f);
    }

    pub fn get(&self, name: &str) -> Option<&TransformFn> {
        self.map.get(name)
    }

    pub fn contains(&self, name: &str) -> bool {
        self.map.contains_key(name)
    }

    pub fn len(&self) -> usize {
        self.map.len()
    }

    pub fn is_empty(&self) -> bool {
        self.map.is_empty()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExecutionGap {
    pub sequence: u64,
    pub operation: Operation,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Effect {
    Insert(ContentNode),
    Wrap {
        base: Vec<ContentNode>,
        wrapper: ContentNode,
    },
    Transform {
        transform: String,
        out: Vec<ContentNode>,
    },
}

#[derive(Debug, Clone, PartialEq)]
pub struct AppliedTarget {
    pub effects: Vec<Effect>,
    pub gaps: Vec<ExecutionGap>,
    pub vetoed: bool,
}

fn transform_key(node: &ContentNode) -> String {
    match node {
        ContentNode::Custom { name, .. } => name.clone(),
        ContentNode::DataView(s) => s.clone(),
        other => format!("{other:?}"),
    }
}

#[derive(Default)]
pub struct OperationRunner {
    transforms: TransformRegistry,
}

impl OperationRunner {
    pub fn new(transforms: TransformRegistry) -> Self {
        Self { transforms }
    }

    pub fn transforms(&mut self) -> &mut TransformRegistry {
        &mut self.transforms
    }

    pub fn apply(&self, base: &[ContentNode], actions: &[ContentAction]) -> AppliedTarget {
        let mut effects: Vec<Effect> = Vec::new();
        let mut gaps: Vec<ExecutionGap> = Vec::new();
        let mut inserts: Vec<ContentNode> = Vec::new();
        let mut vetoed = false;
        let mut veto_at: Option<usize> = None;

        for (i, a) in actions.iter().enumerate() {
            match a.operation {
                Operation::Append => inserts.push(a.content.clone()),
                Operation::Prepend => inserts.insert(0, a.content.clone()),
                Operation::Replace => effects.push(Effect::Insert(a.content.clone())),
                Operation::Wrap => {
                    if base.is_empty() {
                        gaps.push(ExecutionGap {
                            sequence: a.sequence,
                            operation: Operation::Wrap,
                            reason: format!("锚点 `{}` 无已采纳基态可包裹", a.target),
                        });
                    } else {
                        effects.push(Effect::Wrap {
                            base: base.to_vec(),
                            wrapper: a.content.clone(),
                        });
                    }
                }
                Operation::Transform => {
                    let key = transform_key(&a.content);
                    match self.transforms.get(&key) {
                        Some(f) => {
                            let out = f(base.to_vec());
                            effects.push(Effect::Transform {
                                transform: key,
                                out,
                            });
                        }
                        None => gaps.push(ExecutionGap {
                            sequence: a.sequence,
                            operation: Operation::Transform,
                            reason: format!("未注册转换器 `{key}`，无法转换基态"),
                        }),
                    }
                }
                Operation::Observe => {}
                Operation::Veto => {
                    if veto_at.is_none() {
                        veto_at = Some(i);
                    }
                    vetoed = true;
                }
            }
        }

        let has_replace = effects.iter().any(|e| matches!(e, Effect::Insert(_)));
        if !has_replace {
            for ins in inserts {
                effects.push(Effect::Insert(ins));
            }
        }

        if vetoed {
            effects.clear();
            gaps.clear();
        }

        AppliedTarget {
            effects,
            gaps,
            vetoed,
        }
    }
}
