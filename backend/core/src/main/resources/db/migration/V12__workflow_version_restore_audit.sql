ALTER TABLE workflow_audit_events DROP CONSTRAINT workflow_audit_events_action_check;
ALTER TABLE workflow_audit_events ADD CONSTRAINT workflow_audit_events_action_check
    CHECK (action IN ('ACTIVATED', 'SCHEDULE_PAUSED', 'SCHEDULE_RESUMED', 'VERSION_RESTORED'));
