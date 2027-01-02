//! Applies failure policies and rolls back failed activations.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FailurePolicy {
    EmergencyStop,
    RollbackFailed,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SupervisorOutcome {
    pub attempted: usize,
    pub succeeded: Vec<String>,
    pub failed: Vec<SupervisorFailure>,
    pub stopped_early: bool,
}

impl Default for SupervisorOutcome {
    fn default() -> Self {
        Self {
            attempted: 0,
            succeeded: Vec::new(),
            failed: Vec::new(),
            stopped_early: false,
        }
    }
}

impl SupervisorOutcome {
    pub fn failed_ids(&self) -> Vec<String> {
        self.failed.iter().map(|f| f.plugin_id.clone()).collect()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SupervisorFailure {
    pub plugin_id: String,
    pub reason: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FailureSupervisor {
    pub policy: FailurePolicy,
}

impl FailureSupervisor {
    pub fn new(policy: FailurePolicy) -> Self {
        Self { policy }
    }

    pub fn supervise<M, R>(
        &self,
        order: impl IntoIterator<Item = String>,
        try_mount: M,
        mut rollback: R,
    ) -> SupervisorOutcome
    where
        M: Fn(&str) -> Result<(), String>,
        R: FnMut(&str),
    {
        let mut o = SupervisorOutcome::default();
        for id in order {
            o.attempted += 1;
            match try_mount(&id) {
                Ok(()) => o.succeeded.push(id),
                Err(reason) => {
                    rollback(&id);
                    o.failed.push(SupervisorFailure {
                        plugin_id: id.clone(),
                        reason,
                    });
                    if matches!(self.policy, FailurePolicy::EmergencyStop) {
                        o.stopped_early = true;
                        break;
                    }
                }
            }
        }
        o
    }
}
