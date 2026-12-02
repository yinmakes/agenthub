CREATE TABLE IF NOT EXISTS catalog (
    kind VARCHAR(24) NOT NULL,
    id VARCHAR(120) NOT NULL,
    payload TEXT NOT NULL,
    modified_at BIGINT NOT NULL,
    PRIMARY KEY (kind, id)
);
