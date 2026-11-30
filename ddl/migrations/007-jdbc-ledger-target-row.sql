-- PostgreSQL and SQLite. Index existing target row IDs for audit lookups.
CREATE INDEX IF NOT EXISTS idx_line_target_row ON allocation_line (run_id, target_row_id, seq);
