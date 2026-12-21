CREATE TABLE IF NOT EXISTS conversations (
    id VARCHAR(120) PRIMARY KEY,
    title VARCHAR(200) NOT NULL,
    agent_id VARCHAR(120) NOT NULL,
    agent_name VARCHAR(200),
    owner_id VARCHAR(120),
    created_at VARCHAR(64) NOT NULL,
    updated_at VARCHAR(64) NOT NULL,
    updated_epoch_ms BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_conversations_updated ON conversations (updated_epoch_ms DESC, id);
CREATE INDEX IF NOT EXISTS idx_conversations_owner ON conversations (owner_id, updated_epoch_ms DESC);

ALTER TABLE runs ADD COLUMN IF NOT EXISTS conversation_id VARCHAR(120);
CREATE INDEX IF NOT EXISTS idx_runs_conversation ON runs (conversation_id, created_epoch_ms ASC);
