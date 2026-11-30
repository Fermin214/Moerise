CREATE TABLE api_tokens (
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL,
    token_hash TEXT UNIQUE NOT NULL,
    scopes_json TEXT NOT NULL,
    created_at TEXT NOT NULL,
    last_used_at TEXT,
    revoked_at TEXT
);

CREATE TABLE note_revisions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    instance_id TEXT NOT NULL,
    user_name TEXT NOT NULL,
    memo_name TEXT NOT NULL,
    actor_kind TEXT NOT NULL CHECK (actor_kind IN ('human','mcp','import','rollback')),
    actor_id TEXT NOT NULL,
    actor_name TEXT NOT NULL,
    batch_id TEXT,
    op_kind TEXT NOT NULL CHECK (op_kind IN ('create','organize','edit','rollback')),
    reason TEXT,
    before_source_hash TEXT,
    after_source_hash TEXT,
    before_content TEXT,
    before_state TEXT,
    before_tags_json TEXT,
    before_attachments_json TEXT,
    before_update_time TEXT,
    after_content TEXT,
    after_state TEXT,
    after_tags_json TEXT,
    rolled_back_at TEXT,
    created_at TEXT NOT NULL,
    FOREIGN KEY (instance_id,user_name,memo_name) REFERENCES notes(instance_id,user_name,name) ON DELETE CASCADE
);

CREATE INDEX note_revisions_owner ON note_revisions(instance_id,user_name,id DESC);
CREATE INDEX note_revisions_batch ON note_revisions(instance_id,user_name,actor_id,batch_id,id DESC);
CREATE INDEX note_revisions_note ON note_revisions(instance_id,user_name,memo_name);
