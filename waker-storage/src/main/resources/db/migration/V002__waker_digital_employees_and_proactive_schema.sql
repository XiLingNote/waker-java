-- Waker Java Digital Employees, Proactive Signal Perception & HITL Approval Schema (V002)
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

CREATE TABLE digital_employees (
    employee_id VARCHAR(64) PRIMARY KEY,
    employee_no VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(255) NOT NULL,
    role VARCHAR(255) NOT NULL DEFAULT '',
    department VARCHAR(128) NOT NULL DEFAULT '',
    system_prompt TEXT NOT NULL DEFAULT '',
    model VARCHAR(128),
    skills_json TEXT NOT NULL DEFAULT '[]',
    allowed_tools_json TEXT NOT NULL DEFAULT '[]',
    interrupt_on_json TEXT NOT NULL DEFAULT '[]',
    workspace_dir VARCHAR(512),
    max_steps INTEGER NOT NULL DEFAULT 12,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_digital_employees_enabled ON digital_employees (enabled, employee_id);
CREATE INDEX idx_digital_employees_department ON digital_employees (department);

CREATE TABLE signal_sources (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    project_id VARCHAR(64) NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    employee_id VARCHAR(64) NOT NULL DEFAULT 'general-assistant',
    name VARCHAR(255) NOT NULL,
    source_type VARCHAR(32) NOT NULL,
    endpoint_url TEXT NOT NULL,
    config_json TEXT NOT NULL DEFAULT '{}',
    cron_expr VARCHAR(128),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    last_polled_at TIMESTAMP WITH TIME ZONE,
    last_fingerprint VARCHAR(128),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_signal_sources_project_enabled ON signal_sources (project_id, enabled);
CREATE INDEX idx_signal_sources_user_id ON signal_sources (user_id, created_at DESC);
CREATE INDEX idx_signal_sources_enabled ON signal_sources (enabled);

CREATE TABLE signal_events (
    id VARCHAR(64) PRIMARY KEY,
    source_id VARCHAR(64) NOT NULL REFERENCES signal_sources (id) ON DELETE CASCADE,
    content_hash VARCHAR(128) NOT NULL,
    title VARCHAR(512) NOT NULL DEFAULT '',
    url TEXT,
    payload_json TEXT NOT NULL DEFAULT '{}',
    relevance_score DOUBLE PRECISION,
    gate_decision VARCHAR(32) NOT NULL DEFAULT 'pending',
    gate_reason TEXT NOT NULL DEFAULT '',
    session_id VARCHAR(128),
    employee_id VARCHAR(64),
    processed_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_signal_events_source_hash UNIQUE (source_id, content_hash)
);
CREATE INDEX idx_signal_events_source_created ON signal_events (source_id, created_at DESC);
CREATE INDEX idx_signal_events_gate_decision ON signal_events (gate_decision, created_at DESC);
CREATE INDEX idx_signal_events_session_id ON signal_events (session_id);

CREATE TABLE proactive_digests (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    project_id VARCHAR(64) NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    employee_id VARCHAR(64) NOT NULL DEFAULT 'general-assistant',
    event_id VARCHAR(64) REFERENCES signal_events (id) ON DELETE SET NULL,
    session_id VARCHAR(128) NOT NULL,
    title VARCHAR(512) NOT NULL DEFAULT '',
    summary_markdown TEXT NOT NULL,
    urgency VARCHAR(32) NOT NULL DEFAULT 'normal',
    delivery_channel VARCHAR(32) NOT NULL DEFAULT 'web',
    delivery_status VARCHAR(32) NOT NULL DEFAULT 'pending',
    delivered_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_proactive_digests_user_created ON proactive_digests (user_id, created_at DESC);
CREATE INDEX idx_proactive_digests_project_created ON proactive_digests (project_id, created_at DESC);
CREATE INDEX idx_proactive_digests_status ON proactive_digests (delivery_status, created_at ASC);
CREATE INDEX idx_proactive_digests_session_id ON proactive_digests (session_id);

CREATE TABLE tool_approval_requests (
    id VARCHAR(64) PRIMARY KEY,
    session_id VARCHAR(128) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    employee_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    tool_call_id VARCHAR(128) NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    tool_args_json TEXT NOT NULL DEFAULT '{}',
    risk_level VARCHAR(32) NOT NULL DEFAULT 'high',
    status VARCHAR(32) NOT NULL DEFAULT 'pending',
    decided_by VARCHAR(64),
    decision_note TEXT NOT NULL DEFAULT '',
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    decided_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_tool_approvals_session_status ON tool_approval_requests (session_id, status);
CREATE INDEX idx_tool_approvals_user_status ON tool_approval_requests (user_id, status, created_at DESC);
CREATE INDEX idx_tool_approvals_status_expires ON tool_approval_requests (status, expires_at);
