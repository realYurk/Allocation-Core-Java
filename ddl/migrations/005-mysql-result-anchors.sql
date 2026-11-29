-- MySQL only. Run before upgrading the engine. Existing results need no backfill.
CREATE TABLE IF NOT EXISTS allocation_result_anchor (
  run_id     VARCHAR(32) NOT NULL,
  row_offset BIGINT      NOT NULL,
  seq        BIGINT      NOT NULL,
  PRIMARY KEY (run_id, row_offset),
  CONSTRAINT fk_result_anchor_run FOREIGN KEY (run_id) REFERENCES allocation_run (run_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
