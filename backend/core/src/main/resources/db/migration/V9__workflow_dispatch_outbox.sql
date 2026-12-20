CREATE TABLE workflow_dispatch_outbox (
    id uuid PRIMARY KEY,
    run_id uuid NOT NULL REFERENCES workflow_runs(id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL,
    available_at timestamptz NOT NULL,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    lease_token uuid,
    lease_until timestamptz,
    CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX workflow_dispatch_outbox_due_idx
    ON workflow_dispatch_outbox (available_at, created_at, id);
CREATE INDEX workflow_dispatch_outbox_run_idx ON workflow_dispatch_outbox (run_id);
