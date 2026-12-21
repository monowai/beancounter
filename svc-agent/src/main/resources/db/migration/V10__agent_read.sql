-- Kept reads: a statement or screenshot read that runs on in the server after the caller
-- has gone, its outcome fetched later by id. The file is never stored; the outcome is the
-- proposal (merchants and amounts), so rows are purged after agent.reads.retention-hours.
CREATE TABLE IF NOT EXISTS agent_read
(
    id          VARCHAR(36)              NOT NULL PRIMARY KEY,
    owner_id    VARCHAR(36)              NOT NULL,
    subject     VARCHAR(32)              NOT NULL,
    status      VARCHAR(16)              NOT NULL,
    http_status INT,
    body        TEXT,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS ix_agent_read_created_at ON agent_read (created_at);
CREATE INDEX IF NOT EXISTS ix_agent_read_owner ON agent_read (owner_id);
