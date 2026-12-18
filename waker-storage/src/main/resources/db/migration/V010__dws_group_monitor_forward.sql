-- Add group monitoring (watch_chat_ids) and private forward target (forward_to_user) to dws_auto_reply_settings.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

ALTER TABLE dws_auto_reply_settings
    ADD COLUMN IF NOT EXISTS watch_chat_ids TEXT NOT NULL DEFAULT '';

ALTER TABLE dws_auto_reply_settings
    ADD COLUMN IF NOT EXISTS forward_to_user VARCHAR(160) NOT NULL DEFAULT '';
