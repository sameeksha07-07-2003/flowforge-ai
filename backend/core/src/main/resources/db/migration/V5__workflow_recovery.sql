ALTER TABLE workflow_runs ADD COLUMN lease_token uuid;

ALTER TABLE workflow_runs DROP CONSTRAINT workflow_runs_status_check;
ALTER TABLE workflow_runs ADD CONSTRAINT workflow_runs_status_check
    CHECK (status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'SUCCEEDED', 'FAILED', 'SKIPPED', 'CANCELED', 'NEEDS_REVIEW'));

ALTER TABLE workflow_run_steps DROP CONSTRAINT workflow_run_steps_status_check;
ALTER TABLE workflow_run_steps ADD CONSTRAINT workflow_run_steps_status_check
    CHECK (status IN ('PENDING', 'RUNNING', 'WAITING_RETRY', 'SUCCEEDED', 'FAILED', 'SKIPPED', 'CANCELED', 'NEEDS_REVIEW'));

CREATE INDEX workflow_runs_expiring_idx ON workflow_runs (lease_until) WHERE status = 'RUNNING';
