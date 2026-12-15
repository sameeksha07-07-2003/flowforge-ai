ALTER TABLE workflow_schedules ADD COLUMN paused boolean NOT NULL DEFAULT false;

DROP INDEX workflow_schedules_due_idx;
CREATE INDEX workflow_schedules_due_idx ON workflow_schedules (next_run_at) WHERE NOT paused;
