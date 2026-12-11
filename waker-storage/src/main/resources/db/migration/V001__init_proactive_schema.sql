CREATE TABLE IF NOT EXISTS projects (
    id VARCHAR(64) PRIMARY KEY,
    owner_user_id VARCHAR(64) NOT NULL,
    name VARCHAR(255) NOT NULL,
    description TEXT,
    memory_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS signal_sources (
    id VARCHAR(64) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    source_type VARCHAR(32) NOT NULL,
    endpoint_url TEXT NOT NULL,
    cron_expr VARCHAR(64),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    last_polled_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS signal_events (
    id VARCHAR(64) PRIMARY KEY,
    source_id VARCHAR(64) NOT NULL REFERENCES signal_sources(id) ON DELETE CASCADE,
    content_hash VARCHAR(128) NOT NULL,
    title VARCHAR(512),
    payload_json TEXT NOT NULL,
    gate_decision VARCHAR(32) NOT NULL,
    session_id VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (source_id, content_hash)
);

CREATE TABLE IF NOT EXISTS proactive_digests (
    id VARCHAR(64) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    event_id VARCHAR(64) REFERENCES signal_events(id) ON DELETE SET NULL,
    session_id VARCHAR(128) NOT NULL,
    summary_markdown TEXT NOT NULL,
    delivery_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS channel_thread_bindings (
    id VARCHAR(64) PRIMARY KEY,
    channel_type VARCHAR(32) NOT NULL,
    external_user_id VARCHAR(128) NOT NULL,
    external_chat_id VARCHAR(128),
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (channel_type, external_user_id, external_chat_id)
);
