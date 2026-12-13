-- Personal Feishu/Lark (lark-cli) assistant: auto-reply settings and audit logs.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

CREATE TABLE IF NOT EXISTS lark_auto_reply_settings (
    user_id                         VARCHAR(64)  PRIMARY KEY,
    enabled                         BOOLEAN      NOT NULL DEFAULT FALSE,
    mode                            VARCHAR(24)  NOT NULL DEFAULT 'draft_approval',
    employee_id                     VARCHAR(64),
    watch_chat_ids                  TEXT         NOT NULL DEFAULT '',
    poll_interval_seconds           INTEGER      NOT NULL DEFAULT 20,
    allowed_chat_ids                TEXT         NOT NULL DEFAULT '',
    allowed_sender_ids              TEXT         NOT NULL DEFAULT '',
    excluded_senders_json           TEXT         NOT NULL DEFAULT '[]',
    custom_prompt                   TEXT         NOT NULL DEFAULT '',
    reply_suffix                    TEXT         NOT NULL DEFAULT '',
    max_daily_replies               INTEGER      NOT NULL DEFAULT 50,
    conversation_cooldown_seconds   INTEGER      NOT NULL DEFAULT 30,
    version                         BIGINT       NOT NULL DEFAULT 0,
    created_at                      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at                      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS lark_auto_reply_logs (
    id                  VARCHAR(64)  PRIMARY KEY,
    user_id             VARCHAR(64)  NOT NULL,
    event_key           VARCHAR(160) NOT NULL,
    chat_id             VARCHAR(160),
    message_id          VARCHAR(160),
    sender_open_id      VARCHAR(160),
    sender_name         VARCHAR(160),
    incoming_text       TEXT         NOT NULL DEFAULT '',
    reply_text          TEXT         NOT NULL DEFAULT '',
    status              VARCHAR(16)  NOT NULL,
    detail              TEXT         NOT NULL DEFAULT '',
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_lark_auto_reply_logs_event UNIQUE (user_id, event_key)
);

CREATE INDEX IF NOT EXISTS idx_lark_auto_reply_logs_user_created
    ON lark_auto_reply_logs (user_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_lark_auto_reply_logs_user_status
    ON lark_auto_reply_logs (user_id, status);
