-- S16: Employee personal DingTalk (dws) assistant - auto-reply settings and audit logs.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

CREATE TABLE IF NOT EXISTS dws_auto_reply_settings (
    user_id                         VARCHAR(64)  PRIMARY KEY,
    enabled                         BOOLEAN      NOT NULL DEFAULT FALSE,
    mode                            VARCHAR(16)  NOT NULL DEFAULT 'draft',
    scope                           VARCHAR(16)  NOT NULL DEFAULT 'direct',
    employee_id                     VARCHAR(64),
    custom_instructions             TEXT         NOT NULL DEFAULT '',
    excluded_senders_json           TEXT         NOT NULL DEFAULT '[]',
    max_replies_per_hour            INTEGER      NOT NULL DEFAULT 20,
    conversation_cooldown_seconds   INTEGER      NOT NULL DEFAULT 60,
    version                         BIGINT       NOT NULL DEFAULT 0,
    created_at                      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at                      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS dws_auto_reply_logs (
    id                  VARCHAR(64)  PRIMARY KEY,
    user_id             VARCHAR(64)  NOT NULL,
    event_key           VARCHAR(160) NOT NULL,
    listen_kind         VARCHAR(16)  NOT NULL,
    conversation_id     VARCHAR(160),
    sender_open_id      VARCHAR(160),
    sender_name         VARCHAR(160),
    incoming_text       TEXT         NOT NULL DEFAULT '',
    reply_text          TEXT         NOT NULL DEFAULT '',
    status              VARCHAR(16)  NOT NULL,
    detail              TEXT         NOT NULL DEFAULT '',
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_dws_auto_reply_logs_event UNIQUE (user_id, event_key)
);

CREATE INDEX IF NOT EXISTS idx_dws_auto_reply_logs_user_created
    ON dws_auto_reply_logs (user_id, created_at DESC);
