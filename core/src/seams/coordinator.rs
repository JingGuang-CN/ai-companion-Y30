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
        let specs_by_id = specs
            .into_iter()
            .map(|spec| (spec.id.clone(), spec))
            .collect();
        Self { specs: specs_by_id }
    }

    pub fn topo_order(&self) -> Result<Vec<String>, ResolveError> {
        let mut owned_by: HashMap<Capability, String> = HashMap::new();
        let mut specs: Vec<(&String, &PluginSpec)> = self.specs.iter().collect();
        specs.sort_by_key(|(left, _)| *left);
        for (id, spec) in specs {
            for capability in &spec.provides {
                owned_by
                    .entry(capability.clone())
                    .or_insert_with(|| id.clone());
            }
        }

        let mut graph: HashMap<String, HashSet<String>> = HashMap::new();
        for id in self.specs.keys() {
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

        let mut in_degree: HashMap<String, usize> = self
            .specs
            .keys()
            .map(|plugin_id| (plugin_id.clone(), 0))
            .collect();
        for successors in graph.values() {
            for successor in successors {
                *in_degree.get_mut(successor).unwrap() += 1;
            }
        }

        let mut queue: VecDeque<String> = in_degree
            .iter()
            .filter(|(_, degree)| **degree == 0)
            .map(|(plugin_id, _)| plugin_id.clone())
            .collect();
        queue.make_contiguous().sort();

        let mut order: Vec<String> = Vec::with_capacity(self.specs.len());
        while let Some(id) = queue.pop_front() {
            order.push(id.clone());
            let mut successors: Vec<&String> = graph.get(&id).unwrap().iter().collect();
            successors.sort();
            for successor in successors {
                let remaining = in_degree.get_mut(successor).unwrap();
                *remaining -= 1;
                if *remaining == 0 {
                    queue.push_back(successor.clone());
                }
            }
        }

        if order.len() != self.specs.len() {
            let mut cycle: Vec<String> = in_degree
                .iter()
                .filter(|(_, degree)| **degree > 0)
                .map(|(plugin_id, _)| plugin_id.clone())
                .collect();
            cycle.sort();
            return Err(ResolveError::Cycle(cycle));
        }
        Ok(order)
    }

    pub fn readiness(&self, currently_provided: &HashSet<Capability>) -> Vec<Readiness> {
        let mut plugin_ids: Vec<&String> = self.specs.keys().collect();
        plugin_ids.sort();
        let mut readiness_list = Vec::with_capacity(plugin_ids.len());
        for id in plugin_ids {
            let spec = &self.specs[id];
            let missing: Vec<Capability> = spec
                .requires
                .iter()
                .filter(|capability| !currently_provided.contains(*capability))
                .cloned()
                .collect();
            readiness_list.push(Readiness {
                plugin_id: id.clone(),
                missing,
            });
        }
        readiness_list
    }

    pub fn spec_of(&self, id: &str) -> Option<&PluginSpec> {
        self.specs.get(id)
    }
}
