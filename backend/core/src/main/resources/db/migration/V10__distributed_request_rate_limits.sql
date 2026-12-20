CREATE TABLE request_rate_limits (
    policy varchar(32) NOT NULL,
    subject_hash bytea NOT NULL CHECK (octet_length(subject_hash) = 32),
    used integer NOT NULL CHECK (used > 0),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (policy, subject_hash)
);

CREATE INDEX request_rate_limits_expiry_idx ON request_rate_limits (expires_at);
