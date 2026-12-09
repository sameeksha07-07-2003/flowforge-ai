CREATE TABLE workflow_drafts (
    workflow_id uuid PRIMARY KEY REFERENCES workflows(id),
    revision integer NOT NULL CHECK (revision > 0),
    definition jsonb NOT NULL
);

CREATE TABLE workflow_versions (
    workflow_id uuid NOT NULL REFERENCES workflows(id),
    version integer NOT NULL CHECK (version > 0),
    draft_revision integer NOT NULL CHECK (draft_revision > 0),
    definition jsonb NOT NULL,
    activated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (workflow_id, version)
);

ALTER TABLE workflows ADD COLUMN active_version integer;
ALTER TABLE workflows ADD CONSTRAINT workflows_active_version_fk
    FOREIGN KEY (id, active_version) REFERENCES workflow_versions (workflow_id, version);
