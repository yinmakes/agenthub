CREATE TABLE IF NOT EXISTS api_keys (
    id VARCHAR(120) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    key_prefix VARCHAR(32) NOT NULL,
    key_hash VARCHAR(128) NOT NULL UNIQUE,
    owner_id VARCHAR(120) NOT NULL,
    allowed_agent_ids_json TEXT,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    expires_at_ms BIGINT,
    expires_at VARCHAR(64),
    last_used_at VARCHAR(64),
    created_at VARCHAR(64) NOT NULL,
    created_epoch_ms BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_api_keys_owner ON api_keys (owner_id);
CREATE INDEX IF NOT EXISTS idx_api_keys_hash ON api_keys (key_hash);
