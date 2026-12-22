ALTER TABLE workflow_connections DROP CONSTRAINT workflow_connections_kind_check;
ALTER TABLE workflow_connections ADD CONSTRAINT workflow_connections_kind_check CHECK (kind IN ('API', 'RESEND', 'GMAIL'));

CREATE UNIQUE INDEX workflow_connections_gmail_sender_idx ON workflow_connections (owner_id, scope) WHERE kind = 'GMAIL';
