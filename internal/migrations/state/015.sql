ALTER TABLE local_sessions ADD COLUMN client_kind TEXT NOT NULL DEFAULT 'login'
    CHECK (client_kind IN ('login', 'lan-paired'));
