-- Add retry limit, delivery receipt, and delivered timestamp to notification_outbox for receipt tracking and dead-letter handling.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

ALTER TABLE notification_outbox
    ADD COLUMN IF NOT EXISTS max_retries INTEGER NOT NULL DEFAULT 5;

ALTER TABLE notification_outbox
    ADD COLUMN IF NOT EXISTS delivery_receipt VARCHAR(255);

ALTER TABLE notification_outbox
    ADD COLUMN IF NOT EXISTS delivered_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX IF NOT EXISTS idx_notification_outbox_dead_letter
    ON notification_outbox (user_id, status, updated_at DESC);
