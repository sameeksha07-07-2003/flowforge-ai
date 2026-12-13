CREATE TABLE workflow_connections (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES app_users(id),
    kind varchar(10) NOT NULL CHECK (kind IN ('API', 'RESEND')),
    name varchar(80) NOT NULL,
    scope varchar(254) NOT NULL,
    encrypted_key bytea NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX workflow_connections_owner_idx ON workflow_connections (owner_id, created_at DESC);
