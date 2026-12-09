CREATE TABLE workflow_schedules (
    workflow_id uuid PRIMARY KEY REFERENCES workflows(id),
    version integer NOT NULL,
    next_run_at timestamptz NOT NULL,
    FOREIGN KEY (workflow_id, version) REFERENCES workflow_versions(workflow_id, version)
);

CREATE INDEX workflow_schedules_due_idx ON workflow_schedules (next_run_at);

CREATE TABLE workflow_runs (
    id uuid PRIMARY KEY,
    workflow_id uuid NOT NULL REFERENCES workflows(id),
    version integer NOT NULL,
    invocation varchar(9) NOT NULL CHECK (invocation IN ('MANUAL', 'SCHEDULED')),
    scheduled_at timestamptz,
    status varchar(16) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY', 'SUCCEEDED', 'FAILED', 'SKIPPED', 'CANCELED')),
    created_at timestamptz NOT NULL,
    started_at timestamptz,
    finished_at timestamptz,
    next_attempt_at timestamptz,
    lease_until timestamptz,
    cancel_requested boolean NOT NULL DEFAULT false,
    detail text,
    FOREIGN KEY (workflow_id, version) REFERENCES workflow_versions(workflow_id, version),
    UNIQUE (workflow_id, scheduled_at),
    CHECK ((invocation = 'SCHEDULED') = (scheduled_at IS NOT NULL))
);

CREATE INDEX workflow_runs_workflow_idx ON workflow_runs (workflow_id, created_at DESC, id DESC);
CREATE INDEX workflow_runs_queue_idx ON workflow_runs (created_at, id) WHERE status IN ('QUEUED', 'WAITING_RETRY');
CREATE UNIQUE INDEX workflow_runs_one_live_idx ON workflow_runs (workflow_id) WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_RETRY');

CREATE TABLE workflow_run_steps (
    run_id uuid NOT NULL REFERENCES workflow_runs(id),
    step_id uuid NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'WAITING_RETRY', 'SUCCEEDED', 'FAILED', 'SKIPPED', 'CANCELED')),
    attempt_count integer NOT NULL DEFAULT 0,
    retry_count integer NOT NULL DEFAULT 0,
    started_at timestamptz,
    finished_at timestamptz,
    next_retry_at timestamptz,
    response_status integer,
    output_preview text,
    detail text,
    PRIMARY KEY (run_id, step_id)
);

CREATE TABLE workflow_step_attempts (
    run_id uuid NOT NULL,
    step_id uuid NOT NULL,
    attempt integer NOT NULL CHECK (attempt > 0),
    started_at timestamptz NOT NULL,
    finished_at timestamptz,
    response_status integer,
    detail text,
    PRIMARY KEY (run_id, step_id, attempt),
    FOREIGN KEY (run_id, step_id) REFERENCES workflow_run_steps(run_id, step_id)
);
