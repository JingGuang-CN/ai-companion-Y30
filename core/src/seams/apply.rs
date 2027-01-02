//! Applies resolved extension operations to host content.

use std::collections::HashMap;

use crate::seams::extend::{ContentAction, ContentNode, Operation};

pub type TransformFn = Box<dyn Fn(Vec<ContentNode>) -> Vec<ContentNode>>;

#[derive(Default)]
pub struct TransformRegistry {
    transforms: HashMap<String, TransformFn>,
}

impl TransformRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(&mut self, name: impl Into<String>, transform: TransformFn) {
        self.transforms.insert(name.into(), transform);
    }

    pub fn get(&self, name: &str) -> Option<&TransformFn> {
        self.transforms.get(name)
    }

    pub fn contains(&self, name: &str) -> bool {
        self.transforms.contains_key(name)
    }

    pub fn len(&self) -> usize {
        self.transforms.len()
    }

    pub fn is_empty(&self) -> bool {
        self.transforms.is_empty()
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
        output: Vec<ContentNode>,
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

        for (index, action) in actions.iter().enumerate() {
            match action.operation {
                Operation::Append => inserts.push(action.content.clone()),
                Operation::Prepend => inserts.insert(0, action.content.clone()),
                Operation::Replace => effects.push(Effect::Insert(action.content.clone())),
                Operation::Wrap => {
                    if base.is_empty() {
                        gaps.push(ExecutionGap {
                            sequence: action.sequence,
                            operation: Operation::Wrap,
                            reason: format!("锚点 `{}` 无已采纳基态可包裹", action.target),
                        });
                    } else {
                        effects.push(Effect::Wrap {
                            base: base.to_vec(),
                            wrapper: action.content.clone(),
                        });
                    }
                }
                Operation::Transform => {
                    let key = transform_key(&action.content);
                    match self.transforms.get(&key) {
                        Some(transform) => {
                            let output = transform(base.to_vec());
                            effects.push(Effect::Transform {
                                transform: key,
                                output,
                            });
                        }
                        None => gaps.push(ExecutionGap {
                            sequence: action.sequence,
                            operation: Operation::Transform,
                            reason: format!("未注册转换器 `{key}`，无法转换基态"),
                        }),
                    }
                }
                Operation::Observe => {}
                Operation::Veto => {
                    if veto_at.is_none() {
                        veto_at = Some(index);
                    }
                    vetoed = true;
                }
            }
        }

        let has_replacement = effects.iter().any(|e| matches!(e, Effect::Insert(_)));
        if !has_replacement {
            for node in inserts {
                effects.push(Effect::Insert(node));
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
