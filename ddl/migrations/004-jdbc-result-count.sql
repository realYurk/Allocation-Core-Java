-- Apply once to an existing MySQL, PostgreSQL or SQLite schema before upgrading the engine.
-- Existing rows keep a NULL result count and will be counted from the evidence when read.
ALTER TABLE allocation_run ADD COLUMN result_count BIGINT;
