//! Resolves plugin dependency readiness and deterministic startup order.

//! ```text
//! ```
use std::collections::{HashMap, HashSet, VecDeque};

#[derive(Debug, Clone, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Capability(pub String);

#[derive(Debug, Clone, Default)]
pub struct PluginSpec {
    pub id: String,
    pub provides: Vec<Capability>,
    pub requires: Vec<Capability>,
    pub optional: Vec<Capability>,
    pub after: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Readiness {
    pub plugin_id: String,
    pub missing: Vec<Capability>,
}

impl Readiness {
    pub fn is_ready(&self) -> bool {
        self.missing.is_empty()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ResolveError {
    Cycle(Vec<String>),
}

#[derive(Debug, Clone, Default)]
pub struct DependencyCoordinator {
    specs: HashMap<String, PluginSpec>,
}

impl DependencyCoordinator {
    pub fn new(specs: Vec<PluginSpec>) -> Self {
        let map = specs.into_iter().map(|s| (s.id.clone(), s)).collect();
        Self { specs: map }
    }

    pub fn topo_order(&self) -> Result<Vec<String>, ResolveError> {
        let mut owned_by: HashMap<Capability, String> = HashMap::new();
        let mut specs: Vec<(&String, &PluginSpec)> = self.specs.iter().collect();
        specs.sort_by(|(left, _), (right, _)| left.cmp(right));
        for (id, spec) in specs {
            for c in &spec.provides {
                owned_by.entry(c.clone()).or_insert_with(|| id.clone());
            }
        }

        let mut graph: HashMap<String, HashSet<String>> = HashMap::new();
        for (id, _) in &self.specs {
            graph.entry(id.clone()).or_default();
        }
        for (id, spec) in &self.specs {
            for need in &spec.requires {
                if let Some(provider) = owned_by.get(need) {
                    if provider != id {
                        graph.get_mut(provider).unwrap().insert(id.clone());
                    }
                }
            }
            for want in &spec.optional {
                if let Some(provider) = owned_by.get(want) {
                    if provider != id {
                        graph.get_mut(provider).unwrap().insert(id.clone());
                    }
                }
            }
            for after in &spec.after {
                if after != id && self.specs.contains_key(after) {
                    graph.get_mut(after).unwrap().insert(id.clone());
                }
            }
        }

        let mut indeg: HashMap<String, usize> = self.specs.keys().map(|k| (k.clone(), 0)).collect();
        for (_, succs) in &graph {
            for s in succs {
                *indeg.get_mut(s).unwrap() += 1;
            }
        }

        let mut queue: VecDeque<String> = indeg
            .iter()
            .filter(|(_, v)| **v == 0)
            .map(|(k, _)| k.clone())
            .collect();
        queue.make_contiguous().sort();

        let mut order: Vec<String> = Vec::with_capacity(self.specs.len());
        while let Some(id) = queue.pop_front() {
            order.push(id.clone());
            let mut succs: Vec<&String> = graph.get(&id).unwrap().iter().collect();
            succs.sort();
            for s in succs {
                let d = indeg.get_mut(s).unwrap();
                *d -= 1;
                if *d == 0 {
                    queue.push_back(s.clone());
                }
            }
        }

        if order.len() != self.specs.len() {
            let mut cycle: Vec<String> = indeg
                .iter()
                .filter(|(_, v)| **v > 0)
                .map(|(k, _)| k.clone())
                .collect();
            cycle.sort();
            return Err(ResolveError::Cycle(cycle));
        }
        Ok(order)
    }

    pub fn readiness(&self, currently_provided: &HashSet<Capability>) -> Vec<Readiness> {
        let mut ids: Vec<&String> = self.specs.keys().collect();
        ids.sort();
        let mut out = Vec::with_capacity(ids.len());
        for id in ids {
            let spec = &self.specs[id];
            let missing: Vec<Capability> = spec
                .requires
                .iter()
                .filter(|c| !currently_provided.contains(*c))
                .cloned()
                .collect();
            out.push(Readiness {
                plugin_id: id.clone(),
                missing,
            });
        }
        out
    }

    pub fn spec_of(&self, id: &str) -> Option<&PluginSpec> {
        self.specs.get(id)
    }
}
