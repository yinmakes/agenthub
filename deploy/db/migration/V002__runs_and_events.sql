CREATE TABLE IF NOT EXISTS runs (
    id VARCHAR(120) PRIMARY KEY,
    status VARCHAR(24) NOT NULL,
    agent_id VARCHAR(120),
    agent_name VARCHAR(200),
    skill_name VARCHAR(120),
    release_id VARCHAR(120),
    is_draft BOOLEAN NOT NULL DEFAULT FALSE,
    task TEXT NOT NULL,
    model VARCHAR(120),
    output TEXT,
    error TEXT,
    created_at VARCHAR(64) NOT NULL,
    started_at VARCHAR(64),
    finished_at VARCHAR(64),
    duration_ms BIGINT,
    input_tokens INTEGER,
    output_tokens INTEGER,
    total_tokens INTEGER,
    eval_run_id VARCHAR(120),
    owner_id VARCHAR(120),
    created_epoch_ms BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_runs_status ON runs (status);
CREATE INDEX IF NOT EXISTS idx_runs_created ON runs (created_epoch_ms DESC, id);
CREATE INDEX IF NOT EXISTS idx_runs_agent ON runs (agent_id, created_epoch_ms DESC);
CREATE INDEX IF NOT EXISTS idx_runs_eval ON runs (eval_run_id);

CREATE TABLE IF NOT EXISTS run_snapshots (
    run_id VARCHAR(120) PRIMARY KEY,
    payload TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS run_events (
    run_id VARCHAR(120) NOT NULL,
    seq INTEGER NOT NULL,
    kind VARCHAR(16) NOT NULL,
    name VARCHAR(200) NOT NULL,
    call_id VARCHAR(120),
    status VARCHAR(32) NOT NULL,
    input_text TEXT,
    output_text TEXT,
    truncated BOOLEAN NOT NULL DEFAULT FALSE,
    duration_ms BIGINT,
    input_tokens INTEGER,
    output_tokens INTEGER,
    total_tokens INTEGER,
    created_at VARCHAR(64) NOT NULL,
    PRIMARY KEY (run_id, seq)
);
