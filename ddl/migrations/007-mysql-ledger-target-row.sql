-- MySQL only. Apply once to index existing target row IDs for audit lookups.
CREATE INDEX idx_line_target_row ON allocation_line (run_id, target_row_id, seq);
