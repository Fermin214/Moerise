CREATE TABLE local_accounts (
    instance_id TEXT PRIMARY KEY REFERENCES bindings(instance_id),
    author_id TEXT UNIQUE NOT NULL,
    login_name TEXT UNIQUE NOT NULL,
    display_name TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    password_epoch INTEGER NOT NULL DEFAULT 1,
    password_updated_at TEXT NOT NULL,
    created_at TEXT NOT NULL
);

DELETE FROM client_sessions;

CREATE TABLE local_sessions (
    session_hash TEXT PRIMARY KEY,
    instance_id TEXT NOT NULL REFERENCES local_accounts(instance_id),
    author_id TEXT NOT NULL REFERENCES local_accounts(author_id),
    binding_hash TEXT NOT NULL,
    csrf_token TEXT NOT NULL,
    password_epoch INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    last_seen_at INTEGER NOT NULL
);

CREATE INDEX local_sessions_expiry ON local_sessions(expires_at);

CREATE TABLE instance_state (
    instance_id TEXT PRIMARY KEY REFERENCES bindings(instance_id),
    mode TEXT NOT NULL CHECK (mode IN ('ready', 'migrating_from_memos')),
    migrated_from_url TEXT,
    cutover_completed_at TEXT,
    updated_at TEXT NOT NULL
);

INSERT INTO instance_state(instance_id, mode, migrated_from_url, updated_at)
SELECT instance_id, 'migrating_from_memos', NULLIF(base_url, ''),
       strftime('%Y-%m-%dT%H:%M:%fZ', 'now')
FROM bindings;

CREATE TABLE notes (
    instance_id TEXT NOT NULL REFERENCES bindings(instance_id),
    user_name TEXT NOT NULL,
    name TEXT NOT NULL,
    content TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('NORMAL', 'ARCHIVED', 'DELETED')),
    deleted_from_state TEXT CHECK (deleted_from_state IN ('NORMAL', 'ARCHIVED')),
    visibility TEXT NOT NULL DEFAULT 'PRIVATE',
    pinned INTEGER NOT NULL DEFAULT 0,
    tags_json TEXT NOT NULL,
    relations_json TEXT NOT NULL DEFAULT '[]',
    extras_json TEXT NOT NULL DEFAULT '{}',
    source_kind TEXT NOT NULL DEFAULT 'human' CHECK (source_kind IN ('human', 'bot', 'import', 'mcp')),
    source_meta_json TEXT,
    source_hash TEXT NOT NULL,
    create_time TEXT NOT NULL,
    update_time TEXT NOT NULL,
    deleted_at TEXT,
    PRIMARY KEY (instance_id, user_name, name)
);

CREATE INDEX notes_by_state ON notes(instance_id, user_name, state, update_time DESC, name);
CREATE INDEX notes_by_deletion ON notes(instance_id, user_name, deleted_at) WHERE state = 'DELETED';

CREATE TABLE note_attachments (
    instance_id TEXT NOT NULL,
    user_name TEXT NOT NULL,
    name TEXT NOT NULL,
    memo_name TEXT NOT NULL,
    filename TEXT NOT NULL,
    media_type TEXT NOT NULL,
    size_bytes INTEGER NOT NULL CHECK (size_bytes >= 0),
    sha256 TEXT NOT NULL,
    storage_key TEXT NOT NULL,
    create_time TEXT NOT NULL,
    deleted_at TEXT,
    PRIMARY KEY (instance_id, user_name, name),
    FOREIGN KEY (instance_id, user_name, memo_name) REFERENCES notes(instance_id, user_name, name) ON DELETE CASCADE
);

CREATE INDEX note_attachments_by_note ON note_attachments(instance_id, user_name, memo_name, create_time, name);
CREATE INDEX note_attachments_by_storage ON note_attachments(storage_key);
