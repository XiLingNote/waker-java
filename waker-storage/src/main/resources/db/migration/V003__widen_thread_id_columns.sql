-- Widen thread_id columns to VARCHAR(128) to match session_id lengths (e.g. proactive:{projectId}:{eventId}).
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

ALTER TABLE threads_meta ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE runs ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE checkpoints ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE run_events ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE scheduled_tasks ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE scheduled_task_runs ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE subagent_batches ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE thread_shares ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE run_feedback ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE channel_thread_bindings ALTER COLUMN thread_id TYPE VARCHAR(128);
ALTER TABLE project_documents ALTER COLUMN source_thread_id TYPE VARCHAR(128);
