ALTER TABLE workflow_audit_events
    ALTER COLUMN workflow_id DROP NOT NULL,
    ALTER COLUMN version DROP NOT NULL,
    ADD COLUMN connection_id uuid,
    ADD COLUMN connection_name varchar(80),
    ADD COLUMN run_id uuid,
    ADD COLUMN step_id uuid;

ALTER TABLE workflow_audit_events DROP CONSTRAINT workflow_audit_events_action_check;
ALTER TABLE workflow_audit_events ADD CONSTRAINT workflow_audit_events_action_check
    CHECK (action IN ('ACTIVATED', 'SCHEDULE_PAUSED', 'SCHEDULE_RESUMED', 'VERSION_RESTORED',
                      'CONNECTION_CREATED', 'CONNECTION_KEY_ROTATED', 'CONNECTION_DELETED',
                      'RUN_RESUMED', 'RUN_CANCEL_REQUESTED', 'RUN_CANCELED'));

ALTER TABLE workflow_audit_events ADD CONSTRAINT workflow_audit_events_subject_check CHECK (
    (action IN ('CONNECTION_CREATED', 'CONNECTION_KEY_ROTATED', 'CONNECTION_DELETED')
        AND workflow_id IS NULL AND version IS NULL AND connection_id IS NOT NULL AND connection_name IS NOT NULL
        AND run_id IS NULL AND step_id IS NULL)
    OR (action IN ('ACTIVATED', 'SCHEDULE_PAUSED', 'SCHEDULE_RESUMED', 'VERSION_RESTORED',
                   'RUN_RESUMED', 'RUN_CANCEL_REQUESTED', 'RUN_CANCELED')
        AND workflow_id IS NOT NULL AND version IS NOT NULL AND connection_id IS NULL AND connection_name IS NULL
        AND ((action IN ('RUN_RESUMED', 'RUN_CANCEL_REQUESTED', 'RUN_CANCELED')) = (run_id IS NOT NULL))
        AND ((action = 'RUN_RESUMED') = (step_id IS NOT NULL)))
);

CREATE INDEX workflow_audit_actor_idx ON workflow_audit_events (actor_id, occurred_at DESC, id DESC);
