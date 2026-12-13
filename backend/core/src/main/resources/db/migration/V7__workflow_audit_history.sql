CREATE TABLE workflow_audit_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workflow_id uuid NOT NULL,
    version integer NOT NULL,
    actor_id uuid NOT NULL REFERENCES app_users(id),
    action varchar(24) NOT NULL CHECK (action IN ('ACTIVATED', 'SCHEDULE_PAUSED', 'SCHEDULE_RESUMED')),
    occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (workflow_id, version) REFERENCES workflow_versions(workflow_id, version)
);

CREATE INDEX workflow_audit_workflow_idx ON workflow_audit_events (workflow_id, occurred_at DESC, id DESC);
