CREATE TABLE app_users (
    id uuid PRIMARY KEY,
    full_name varchar(120) NOT NULL,
    email varchar(254) NOT NULL UNIQUE,
    password_hash text,
    google_subject varchar(255) UNIQUE,
    policy_version varchar(80) NOT NULL,
    policy_accepted_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (password_hash IS NOT NULL OR google_subject IS NOT NULL)
);

CREATE TABLE password_reset_tokens (
    token_hash varchar(64) PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);

CREATE INDEX password_reset_user_idx ON password_reset_tokens(user_id);
CREATE INDEX password_reset_expiry_idx ON password_reset_tokens(expires_at);

CREATE TABLE spring_session (
    primary_id char(36) PRIMARY KEY,
    session_id char(36) NOT NULL UNIQUE,
    creation_time bigint NOT NULL,
    last_access_time bigint NOT NULL,
    max_inactive_interval integer NOT NULL,
    expiry_time bigint NOT NULL,
    principal_name varchar(100)
);

CREATE INDEX spring_session_expiry_idx ON spring_session(expiry_time);
CREATE INDEX spring_session_principal_idx ON spring_session(principal_name);

CREATE TABLE spring_session_attributes (
    session_primary_id char(36) NOT NULL REFERENCES spring_session(primary_id) ON DELETE CASCADE,
    attribute_name varchar(200) NOT NULL,
    attribute_bytes bytea NOT NULL,
    PRIMARY KEY (session_primary_id, attribute_name)
);
