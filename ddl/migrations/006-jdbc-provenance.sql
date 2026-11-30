-- PostgreSQL and SQLite. Apply before upgrading. Existing runs need no backfill.
CREATE TABLE IF NOT EXISTS allocation_provenance (
  run_id         VARCHAR(32) NOT NULL REFERENCES allocation_run (run_id) ON DELETE CASCADE,
  seq            BIGINT      NOT NULL,
  kind           CHAR(1)     NOT NULL,
  stage_id       VARCHAR(64) NOT NULL,
  subject_key    TEXT        NOT NULL,
  subject_sha256 CHAR(64)    NOT NULL,
  event_code     VARCHAR(32),
  parent_row_id  TEXT        NOT NULL,
  amount         BIGINT      NOT NULL,
  PRIMARY KEY (run_id, seq)
);
CREATE INDEX IF NOT EXISTS idx_provenance_subject ON allocation_provenance (run_id, kind, subject_sha256, seq);
