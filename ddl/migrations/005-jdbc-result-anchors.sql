-- PostgreSQL and SQLite. Run before upgrading the engine. Existing results need no backfill.
CREATE TABLE IF NOT EXISTS allocation_result_anchor (
  run_id     VARCHAR(32) NOT NULL REFERENCES allocation_run (run_id) ON DELETE CASCADE,
  row_offset BIGINT      NOT NULL,
  seq        BIGINT      NOT NULL,
  PRIMARY KEY (run_id, row_offset)
);
