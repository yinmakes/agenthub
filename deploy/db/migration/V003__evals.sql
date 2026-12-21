CREATE TABLE IF NOT EXISTS eval_runs (
    id VARCHAR(120) PRIMARY KEY,
    suite_id VARCHAR(120) NOT NULL,
    suite_name VARCHAR(200) NOT NULL,
    agent_id VARCHAR(120) NOT NULL,
    agent_name VARCHAR(200),
    skill_name VARCHAR(120),
    release_id VARCHAR(120),
    draft_name VARCHAR(120),
    model VARCHAR(120),
    status VARCHAR(24) NOT NULL,
    total_cases INTEGER NOT NULL,
    pass_count INTEGER NOT NULL DEFAULT 0,
    fail_count INTEGER NOT NULL DEFAULT 0,
    total_duration_ms BIGINT,
    total_tokens INTEGER,
    created_by VARCHAR(120),
    created_at VARCHAR(64) NOT NULL,
    finished_at VARCHAR(64),
    created_epoch_ms BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_eval_runs_suite ON eval_runs (suite_id, created_epoch_ms DESC);
CREATE INDEX IF NOT EXISTS idx_eval_runs_status ON eval_runs (status);

CREATE TABLE IF NOT EXISTS eval_case_results (
    eval_run_id VARCHAR(120) NOT NULL,
    case_index INTEGER NOT NULL,
    case_id VARCHAR(120) NOT NULL,
    case_name VARCHAR(200) NOT NULL,
    task TEXT NOT NULL,
    run_id VARCHAR(120),
    status VARCHAR(24) NOT NULL,
    passed BOOLEAN,
    failures_json TEXT,
    duration_ms BIGINT,
    total_tokens INTEGER,
    PRIMARY KEY (eval_run_id, case_index)
);
