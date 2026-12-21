CREATE TABLE IF NOT EXISTS users (
    id VARCHAR(120) PRIMARY KEY,
    username VARCHAR(64) NOT NULL UNIQUE,
    display_name VARCHAR(120) NOT NULL,
    password_hash VARCHAR(256) NOT NULL,
    role VARCHAR(24) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at VARCHAR(64) NOT NULL
);

CREATE TABLE IF NOT EXISTS user_sessions (
    token_hash VARCHAR(128) PRIMARY KEY,
    user_id VARCHAR(120) NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    created_at VARCHAR(64) NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sessions_user ON user_sessions (user_id);
CREATE INDEX IF NOT EXISTS idx_sessions_exp ON user_sessions (expires_at_ms);

CREATE TABLE IF NOT EXISTS audit_logs (
    id VARCHAR(120) PRIMARY KEY,
    actor_id VARCHAR(120),
    actor_name VARCHAR(120),
    action VARCHAR(64) NOT NULL,
    resource_type VARCHAR(64),
    resource_id VARCHAR(120),
    outcome VARCHAR(24) NOT NULL,
    detail VARCHAR(500),
    created_at VARCHAR(64) NOT NULL,
    created_epoch_ms BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_audit_created ON audit_logs (created_epoch_ms DESC);
