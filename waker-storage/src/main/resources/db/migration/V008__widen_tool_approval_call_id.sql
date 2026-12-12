-- Widen tool_call_id so Gemini/LiteLLM thought-signature tool call IDs (often 250+ chars)
-- are persisted verbatim; HITL resume requires an exact match with the suspended agent state.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

ALTER TABLE tool_approval_requests ALTER COLUMN tool_call_id TYPE VARCHAR(4096);
