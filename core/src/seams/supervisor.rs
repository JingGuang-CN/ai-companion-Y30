//! Applies failure policies and rolls back failed activations.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FailurePolicy {
    EmergencyStop,
    RollbackFailed,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SupervisorOutcome {
    pub attempted: usize,
    pub succeeded: Vec<String>,
    pub failed: Vec<SupervisorFailure>,
    pub stopped_early: bool,
}

impl SupervisorOutcome {
    pub fn failed_ids(&self) -> Vec<String> {
        self.failed
            .iter()
            .map(|failure| failure.plugin_id.clone())
            .collect()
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
        let mut outcome = SupervisorOutcome::default();
        for id in order {
            outcome.attempted += 1;
            match try_mount(&id) {
                Ok(()) => outcome.succeeded.push(id),
                Err(reason) => {
                    rollback(&id);
                    outcome.failed.push(SupervisorFailure {
                        plugin_id: id.clone(),
                        reason,
                    });
                    if matches!(self.policy, FailurePolicy::EmergencyStop) {
                        outcome.stopped_early = true;
                        break;
                    }
                }
            }
        }
        outcome
    }
}
