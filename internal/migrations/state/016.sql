CREATE TABLE oauth_grants (
    id TEXT PRIMARY KEY NOT NULL,
    issuer TEXT NOT NULL,
    client_id TEXT NOT NULL,
    client_name TEXT NOT NULL,
    client_host TEXT NOT NULL,
    resource TEXT NOT NULL,
    scopes_json TEXT NOT NULL,
    allow_refresh INTEGER NOT NULL DEFAULT 1 CHECK (allow_refresh IN (0, 1)),
    offline_access INTEGER NOT NULL DEFAULT 0 CHECK (offline_access IN (0, 1)),
    created_at TEXT NOT NULL,
    last_used_at TEXT,
    revoked_at TEXT
);

CREATE INDEX oauth_grants_active ON oauth_grants(revoked_at, created_at DESC, id DESC);
CREATE INDEX oauth_grants_issuer ON oauth_grants(issuer, revoked_at);

CREATE TABLE oauth_codes (
    code_hash TEXT PRIMARY KEY NOT NULL,
    issuer TEXT NOT NULL,
    client_id TEXT NOT NULL,
    client_name TEXT NOT NULL,
    client_host TEXT NOT NULL,
    redirect_uri TEXT NOT NULL,
    code_challenge TEXT NOT NULL,
    resource TEXT NOT NULL,
    scopes_json TEXT NOT NULL,
    allow_refresh INTEGER NOT NULL DEFAULT 1 CHECK (allow_refresh IN (0, 1)),
    offline_access INTEGER NOT NULL DEFAULT 0 CHECK (offline_access IN (0, 1)),
    session_hash TEXT NOT NULL,
    binding_hash TEXT NOT NULL,
    password_epoch INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    used_at TEXT,
    used_grant_id TEXT
);

CREATE INDEX oauth_codes_expiry ON oauth_codes(expires_at);

CREATE TABLE oauth_tokens (
    token_hash TEXT PRIMARY KEY NOT NULL,
    grant_id TEXT NOT NULL REFERENCES oauth_grants(id) ON DELETE CASCADE,
    scopes_json TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX oauth_tokens_grant ON oauth_tokens(grant_id);
CREATE INDEX oauth_tokens_expiry ON oauth_tokens(expires_at);

CREATE TABLE oauth_refresh_tokens (
    token_hash TEXT PRIMARY KEY NOT NULL,
    grant_id TEXT NOT NULL REFERENCES oauth_grants(id) ON DELETE CASCADE,
    expires_at INTEGER NOT NULL,
    rotated_at INTEGER,
    created_at TEXT NOT NULL
);

CREATE INDEX oauth_refresh_grant ON oauth_refresh_tokens(grant_id);
CREATE INDEX oauth_refresh_expiry ON oauth_refresh_tokens(expires_at);
