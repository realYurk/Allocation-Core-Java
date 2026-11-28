-- PostgreSQL only. Run with the allocation schema on the search path.
-- The new indexes are built before the old indexes are removed.
BEGIN;
CREATE INDEX IF NOT EXISTS idx_line_target_hash ON allocation_line USING hash (target_key);
CREATE INDEX IF NOT EXISTS idx_line_pool_hash ON allocation_line USING hash (pool_key);
CREATE INDEX IF NOT EXISTS idx_line_stage_rule ON allocation_line (run_id, stage_id, rule_id);
DROP INDEX IF EXISTS idx_line_target;
DROP INDEX IF EXISTS idx_line_pool;
COMMIT;
