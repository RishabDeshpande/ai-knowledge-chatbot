-- V4: user accounts and login sessions. Additive only: two new tables; existing tables and rows are untouched.
-- Conversations and usage records recorded before V4 keep their anonymous owner ids (X-User-Id values or ip:...).
-- Account ids start with "u:", which those ids never contain, so no account can take over earlier data.
-- Matches the schema Hibernate derives from UserAccount / UserSession (checked by SchemaMigrationTest).

CREATE TABLE app_user (
    id VARCHAR(40) NOT NULL,
    email VARCHAR(254) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    last_login_at TIMESTAMP(6) WITH TIME ZONE,
    PRIMARY KEY (id)
);
CREATE UNIQUE INDEX uk_app_user_email ON app_user (email);

-- Only the SHA-256 hash of a session token is stored.
CREATE TABLE user_session (
    token_hash VARCHAR(64) NOT NULL,
    user_id VARCHAR(40) NOT NULL,
    created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    PRIMARY KEY (token_hash)
);
CREATE INDEX idx_session_user ON user_session (user_id);
CREATE INDEX idx_session_expires ON user_session (expires_at);
