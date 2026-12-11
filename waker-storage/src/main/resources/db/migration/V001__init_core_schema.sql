-- Waker Java Core Schema (V001)
-- Inherits full DeerFlow Java core workspace, auth, threads, runs, checkpoints, memories,
-- scheduled tasks, subagent batches, shares, feedback, and IM channel persistence tables.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

CREATE TABLE users (
    id VARCHAR(64) PRIMARY KEY,
    username VARCHAR(128) NOT NULL UNIQUE,
    email VARCHAR(255) UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    role VARCHAR(32) NOT NULL DEFAULT 'user',
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    token_version INTEGER NOT NULL DEFAULT 1,
    preferences_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE pats (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name VARCHAR(128) NOT NULL,
    token_prefix VARCHAR(32) NOT NULL,
    token_digest VARCHAR(128) NOT NULL UNIQUE,
    scopes_json TEXT NOT NULL DEFAULT '[]',
    last_used_at TIMESTAMP WITH TIME ZONE,
    expires_at TIMESTAMP WITH TIME ZONE,
    revoked_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_pats_user_id ON pats (user_id);

CREATE TABLE projects (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name VARCHAR(255) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    instructions TEXT NOT NULL DEFAULT '',
    is_archived BOOLEAN NOT NULL DEFAULT FALSE,
    memory_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_projects_user_id ON projects (user_id);

CREATE TABLE project_documents (
    id VARCHAR(64) PRIMARY KEY,
    project_id VARCHAR(64),
    user_id VARCHAR(64) NOT NULL,
    name VARCHAR(512) NOT NULL,
    size_bytes BIGINT NOT NULL DEFAULT 0,
    sha256 VARCHAR(64) NOT NULL,
    mime_type VARCHAR(128) NOT NULL DEFAULT 'application/octet-stream',
    stored_relpath VARCHAR(512) NOT NULL,
    markdown_relpath VARCHAR(512),
    summary TEXT,
    source_thread_id VARCHAR(64),
    source_kind VARCHAR(64),
    source_name VARCHAR(512),
    trashed_at TIMESTAMP WITH TIME ZONE,
    trash_origin_project_id VARCHAR(64),
    trash_origin_project_name VARCHAR(255),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_project_documents_project_active ON project_documents (project_id, trashed_at, created_at DESC);
CREATE INDEX idx_project_documents_user_trashed ON project_documents (user_id, trashed_at DESC);
CREATE INDEX idx_project_documents_project_sha256 ON project_documents (project_id, sha256);

CREATE TABLE threads_meta (
    thread_id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    project_id VARCHAR(64) REFERENCES projects (id) ON DELETE SET NULL,
    title VARCHAR(512) NOT NULL DEFAULT '',
    agent_name VARCHAR(128) NOT NULL DEFAULT 'default',
    status VARCHAR(32) NOT NULL DEFAULT 'idle',
    message_seq BIGINT NOT NULL DEFAULT 0,
    goal_state_json TEXT NOT NULL DEFAULT '{}',
    metadata_json TEXT NOT NULL DEFAULT '{}',
    deleted_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_threads_meta_user_id ON threads_meta (user_id, updated_at DESC);
CREATE INDEX idx_threads_meta_project_id ON threads_meta (project_id);

CREATE TABLE runs (
    run_id VARCHAR(64) PRIMARY KEY,
    thread_id VARCHAR(64) NOT NULL REFERENCES threads_meta (thread_id) ON DELETE CASCADE,
    user_id VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128),
    status VARCHAR(32) NOT NULL DEFAULT 'queued',
    model_name VARCHAR(128),
    input_json TEXT NOT NULL DEFAULT '{}',
    output_json TEXT NOT NULL DEFAULT '{}',
    error_code VARCHAR(64),
    error_message TEXT,
    token_usage_json TEXT NOT NULL DEFAULT '{}',
    started_at TIMESTAMP WITH TIME ZONE,
    finished_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_runs_thread_idempotency UNIQUE (thread_id, idempotency_key)
);
CREATE INDEX idx_runs_thread_id ON runs (thread_id, created_at DESC);
CREATE INDEX idx_runs_user_id ON runs (user_id, created_at DESC);

CREATE TABLE checkpoints (
    checkpoint_id VARCHAR(64) PRIMARY KEY,
    thread_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    parent_checkpoint_id VARCHAR(64),
    branch_name VARCHAR(128) NOT NULL DEFAULT 'main',
    node_name VARCHAR(128) NOT NULL,
    step_count INTEGER NOT NULL DEFAULT 0,
    state_json TEXT NOT NULL,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_checkpoints_thread_branch ON checkpoints (thread_id, branch_name, step_count DESC, created_at DESC);
CREATE INDEX idx_checkpoints_run_id ON checkpoints (run_id, step_count ASC);

CREATE TABLE run_events (
    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    thread_id VARCHAR(64) NOT NULL,
    seq_no BIGINT NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    payload_json TEXT NOT NULL,
    sealed BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_run_events_run_seq UNIQUE (run_id, seq_no)
);
CREATE INDEX idx_run_events_thread_id ON run_events (thread_id, id ASC);

CREATE TABLE memories (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    agent_name VARCHAR(128) NOT NULL DEFAULT 'default',
    project_id VARCHAR(64) REFERENCES projects (id) ON DELETE CASCADE,
    scope VARCHAR(32) NOT NULL DEFAULT 'global',
    fact_text TEXT NOT NULL,
    confidence DOUBLE PRECISION NOT NULL DEFAULT 0.8,
    correction_boost DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    half_life_days DOUBLE PRECISION NOT NULL DEFAULT 30.0,
    last_accessed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_memories_user_agent ON memories (user_id, agent_name, scope);
CREATE INDEX idx_memories_project_id ON memories (project_id);

CREATE TABLE scheduled_tasks (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    thread_id VARCHAR(64),
    name VARCHAR(255) NOT NULL,
    schedule_type VARCHAR(32) NOT NULL DEFAULT 'cron',
    cron_expression VARCHAR(128) NOT NULL,
    run_at TIMESTAMP WITH TIME ZONE,
    timezone VARCHAR(64) NOT NULL DEFAULT 'UTC',
    prompt TEXT NOT NULL,
    stop_condition TEXT,
    status VARCHAR(32) NOT NULL DEFAULT 'active',
    last_run_at TIMESTAMP WITH TIME ZONE,
    next_run_at TIMESTAMP WITH TIME ZONE,
    notification_config_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_scheduled_tasks_user_status ON scheduled_tasks (user_id, status);

CREATE TABLE scheduled_task_runs (
    id VARCHAR(64) PRIMARY KEY,
    task_id VARCHAR(64) NOT NULL REFERENCES scheduled_tasks (id) ON DELETE CASCADE,
    user_id VARCHAR(64) NOT NULL,
    thread_id VARCHAR(64),
    trigger_type VARCHAR(32) NOT NULL DEFAULT 'cron',
    status VARCHAR(32) NOT NULL DEFAULT 'running',
    output_summary TEXT NOT NULL DEFAULT '',
    error_message TEXT,
    stop_triggered BOOLEAN NOT NULL DEFAULT FALSE,
    started_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_scheduled_task_runs_task_id ON scheduled_task_runs (task_id, started_at DESC);
CREATE INDEX idx_scheduled_task_runs_user_id ON scheduled_task_runs (user_id, started_at DESC);

CREATE TABLE notification_outbox (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64),
    channel_type VARCHAR(32) NOT NULL,
    payload_json TEXT NOT NULL DEFAULT '{}',
    status VARCHAR(32) NOT NULL DEFAULT 'pending',
    retry_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_notification_outbox_status ON notification_outbox (status, created_at ASC);
CREATE INDEX idx_notification_outbox_user_id ON notification_outbox (user_id, created_at DESC);

CREATE TABLE subagent_batches (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    thread_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'pending',
    summary_text TEXT NOT NULL DEFAULT '',
    artifacts_json TEXT NOT NULL DEFAULT '{}',
    acceptance_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_subagent_batches_thread_id ON subagent_batches (thread_id, created_at DESC);

CREATE TABLE subagent_batch_items (
    id VARCHAR(64) PRIMARY KEY,
    batch_id VARCHAR(64) NOT NULL REFERENCES subagent_batches (id) ON DELETE CASCADE,
    item_key VARCHAR(128) NOT NULL,
    role_name VARCHAR(64) NOT NULL DEFAULT 'general_purpose',
    model_name VARCHAR(128),
    prompt TEXT NOT NULL,
    depends_on_json TEXT NOT NULL DEFAULT '[]',
    status VARCHAR(32) NOT NULL DEFAULT 'pending',
    lease_owner VARCHAR(128),
    lease_expires_at TIMESTAMP WITH TIME ZONE,
    result_summary TEXT NOT NULL DEFAULT '',
    sources_json TEXT NOT NULL DEFAULT '[]',
    artifacts_json TEXT NOT NULL DEFAULT '{}',
    error_message TEXT,
    started_at TIMESTAMP WITH TIME ZONE,
    finished_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_subagent_batch_item_key UNIQUE (batch_id, item_key)
);
CREATE INDEX idx_subagent_batch_items_batch_id ON subagent_batch_items (batch_id, status);

CREATE TABLE thread_shares (
    id VARCHAR(64) PRIMARY KEY,
    share_token VARCHAR(128) NOT NULL UNIQUE,
    thread_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    checkpoint_id VARCHAR(64),
    seq_no BIGINT NOT NULL DEFAULT 0,
    snapshot_json TEXT NOT NULL,
    artifacts_json TEXT NOT NULL DEFAULT '[]',
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    revoked_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_thread_shares_thread_user ON thread_shares (thread_id, user_id);
CREATE INDEX idx_thread_shares_token ON thread_shares (share_token);

CREATE TABLE run_feedback (
    id VARCHAR(64) PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    thread_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    message_id VARCHAR(64),
    rating INTEGER NOT NULL,
    comment TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_run_feedback_run ON run_feedback (run_id, created_at DESC);
CREATE INDEX idx_run_feedback_user_run ON run_feedback (thread_id, run_id, user_id);

CREATE TABLE channel_thread_bindings (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    channel_type VARCHAR(32) NOT NULL,
    external_chat_id VARCHAR(255) NOT NULL,
    external_user_id VARCHAR(255) NOT NULL,
    thread_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128) NOT NULL,
    employee_id VARCHAR(64) NOT NULL DEFAULT 'general-assistant',
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_channel_binding UNIQUE (channel_type, external_chat_id, external_user_id)
);
CREATE INDEX idx_channel_bindings_user_id ON channel_thread_bindings (user_id);
CREATE INDEX idx_channel_bindings_thread_id ON channel_thread_bindings (thread_id);
CREATE INDEX idx_channel_bindings_session_id ON channel_thread_bindings (session_id);

CREATE TABLE channel_connections (
    id VARCHAR(64) PRIMARY KEY,
    owner_user_id VARCHAR(64) NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    provider VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'connected',
    external_account_id VARCHAR(255) NOT NULL,
    external_account_name VARCHAR(255),
    workspace_id VARCHAR(255),
    workspace_name VARCHAR(255),
    scopes_json TEXT NOT NULL DEFAULT '[]',
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_channel_connection_external UNIQUE (provider, external_account_id)
);
CREATE INDEX idx_channel_connections_owner ON channel_connections (owner_user_id, updated_at DESC);
CREATE INDEX idx_channel_connections_provider ON channel_connections (provider, status);

CREATE TABLE channel_connect_codes (
    code VARCHAR(128) PRIMARY KEY,
    owner_user_id VARCHAR(64) NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    provider VARCHAR(32) NOT NULL,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    consumed_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_channel_connect_codes_owner_provider ON channel_connect_codes (owner_user_id, provider, expires_at);

CREATE TABLE channel_runtime_configs (
    provider VARCHAR(32) PRIMARY KEY,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    config_json TEXT NOT NULL DEFAULT '{}',
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
