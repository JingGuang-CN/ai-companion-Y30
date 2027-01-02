use yoruprism_core::seams::supervisor::{FailurePolicy, FailureSupervisor};

#[test]
fn supervisor_emergency_stop_on_first_failure() {
    let supervisor = FailureSupervisor::new(FailurePolicy::EmergencyStop);

    let order = vec!["A".to_string(), "B".to_string(), "C".to_string()];

    let outcome = supervisor.supervise(
        order,
        |id| {
            if id == "B" {
                Err("B failed".to_string())
            } else {
                Ok(())
            }
        },
        |_id| {
            // rollback
        },
    );

    assert_eq!(outcome.attempted, 2);
    assert_eq!(outcome.succeeded, vec!["A".to_string()]);
    assert_eq!(outcome.failed.len(), 1);
    assert_eq!(outcome.failed[0].plugin_id, "B");
    assert!(outcome.stopped_early);
}

#[test]
fn supervisor_rollback_failed_continues() {
    let supervisor = FailureSupervisor::new(FailurePolicy::RollbackFailed);

    let order = vec!["A".to_string(), "B".to_string(), "C".to_string()];

    let mut rolled_back = Vec::new();

    let outcome = supervisor.supervise(
        order,
        |id| {
            if id == "B" {
                Err("B failed".to_string())
            } else {
                Ok(())
            }
        },
        |id| {
            rolled_back.push(id.to_string());
        },
    );

    assert_eq!(outcome.attempted, 3);
    assert_eq!(outcome.succeeded, vec!["A".to_string(), "C".to_string()]);
    assert_eq!(outcome.failed.len(), 1);
    assert_eq!(outcome.failed[0].plugin_id, "B");
    assert!(!outcome.stopped_early);

    assert_eq!(rolled_back, vec!["B".to_string()]);
}

#[test]
fn supervisor_all_succeed() {
    let supervisor = FailureSupervisor::new(FailurePolicy::EmergencyStop);

    let order = vec!["A".to_string(), "B".to_string(), "C".to_string()];

    let outcome = supervisor.supervise(order, |_| Ok(()), |_| {});

    assert_eq!(outcome.attempted, 3);
    assert_eq!(
        outcome.succeeded,
        vec!["A".to_string(), "B".to_string(), "C".to_string()]
    );
    assert!(outcome.failed.is_empty());
    assert!(!outcome.stopped_early);
}

#[test]
fn supervisor_all_fail() {
    let supervisor = FailureSupervisor::new(FailurePolicy::RollbackFailed);

    let order = vec!["A".to_string(), "B".to_string()];

    let outcome = supervisor.supervise(order, |id| Err(format!("{} failed", id)), |_| {});

    assert_eq!(outcome.attempted, 2);
    assert!(outcome.succeeded.is_empty());
    assert_eq!(outcome.failed.len(), 2);
    assert!(!outcome.stopped_early);
}

#[test]
fn supervisor_failed_ids_for_retry() {
    let supervisor = FailureSupervisor::new(FailurePolicy::RollbackFailed);

    let order = vec!["A".to_string(), "B".to_string(), "C".to_string()];

    let outcome = supervisor.supervise(
        order,
        |id| {
            if id == "B" {
                Err("B failed".to_string())
            } else {
                Ok(())
            }
        },
        |_| {},
    );

    let retry_ids = outcome.failed_ids();
    assert_eq!(retry_ids, vec!["B".to_string()]);

    let retry_outcome = supervisor.supervise(retry_ids, |_| Ok(()), |_| {});

    assert_eq!(retry_outcome.succeeded, vec!["B".to_string()]);
    assert!(retry_outcome.failed.is_empty());
}

#[test]
fn supervisor_empty_order() {
    let supervisor = FailureSupervisor::new(FailurePolicy::EmergencyStop);

    let order: Vec<String> = vec![];

    let outcome = supervisor.supervise(order, |_| Ok(()), |_| {});

    assert_eq!(outcome.attempted, 0);
    assert!(outcome.succeeded.is_empty());
    assert!(outcome.failed.is_empty());
    assert!(!outcome.stopped_early);
}
