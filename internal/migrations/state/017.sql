CREATE TABLE mcp_batch_writes (
    instance_id TEXT NOT NULL,
    user_name TEXT NOT NULL,
    actor_id TEXT NOT NULL,
    idempotency_key TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    batch_id TEXT NOT NULL,
    response_json TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY (instance_id, user_name, actor_id, idempotency_key)
);
