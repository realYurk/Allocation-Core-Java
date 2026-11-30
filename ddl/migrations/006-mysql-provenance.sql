-- MySQL only. Apply before upgrading. Existing runs need no backfill.
CREATE TABLE IF NOT EXISTS allocation_provenance (
  run_id         VARCHAR(32) NOT NULL,
  seq            BIGINT      NOT NULL,
  kind           CHAR(1)     NOT NULL,
  stage_id       VARCHAR(64) NOT NULL,
  subject_key    LONGTEXT    NOT NULL,
  subject_sha256 CHAR(64)    NOT NULL,
  event_code     VARCHAR(32),
  parent_row_id  LONGTEXT    NOT NULL,
  amount         BIGINT      NOT NULL,
  PRIMARY KEY (run_id, seq),
  KEY idx_provenance_subject (run_id, kind, subject_sha256, seq),
  CONSTRAINT fk_provenance_run FOREIGN KEY (run_id) REFERENCES allocation_run (run_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
