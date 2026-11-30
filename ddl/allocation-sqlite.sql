-- Allocation Core — SQLite schema, for local runs and tests.
--
-- This is not a production target: SQLite locks the whole database for writes, and a run's evidence is
-- written in one burst. It exists so the schema itself is executable in CI and so a laptop deployment
-- has somewhere to put a run. MySQL and PostgreSQL are the supported production targets.
--
-- Money convention is the same everywhere: *_amount columns are integer counts of 10^-precision units.
--
-- Foreign keys are enforced per connection in SQLite, so a client must issue PRAGMA foreign_keys = ON.


-- tenant_id is '' for a single-tenant deployment, which is why the same statements run everywhere: a
-- host without tenants writes the default and the composite unique key degenerates into the key on
-- idempotency_key that it always was. The child tables below carry no tenant column — run_id is a
-- global primary key, so a row can only be reached through a run, and it is the run that is filtered.
CREATE TABLE IF NOT EXISTS allocation_run (
  run_id          TEXT    PRIMARY KEY,
  tenant_id       TEXT    NOT NULL DEFAULT '',
  rule_code       TEXT    NOT NULL,
  rule_sha256     TEXT    NOT NULL,
  -- The rule this run executed, byte for byte. TEXT and not a JSON type on purpose: MySQL's JSON and
  -- PostgreSQL's jsonb both normalise what you put in (key order, whitespace, number formatting), and the
  -- digest recorded above is a digest of the exact bytes. A database that reformats the document would
  -- make every run fail its own integrity check.
  rule_json       TEXT,
  idempotency_key TEXT,
  request_sha256  TEXT    NOT NULL,
  status          TEXT    NOT NULL,
  scale           INTEGER NOT NULL,
  input_amount    INTEGER NOT NULL DEFAULT 0,
  output_amount   INTEGER NOT NULL DEFAULT 0,
  pool_count      INTEGER NOT NULL DEFAULT 0,
  row_count       INTEGER NOT NULL DEFAULT 0,
  result_count    INTEGER,
  engine_version  TEXT    NOT NULL,
  failure_code    TEXT,
  failure_message TEXT,
  started_at      INTEGER NOT NULL,
  finished_at     INTEGER,
  create_time     TEXT    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  -- Scoped to the tenant: two companies both numbering their monthly batch "2026-01" is normal, and an
  -- index that made the second one fail would be a bug with a plausible-looking error message.
  UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_run_rule_time ON allocation_run (rule_code, create_time);
CREATE INDEX IF NOT EXISTS idx_run_status ON allocation_run (status, create_time);

-- A pool's balance proof, one row per pool per stage. The primary key is (run_id, seq) rather than
-- (run_id, stage_id, pool_key) for the same reason allocation_line and allocation_result use a seq:
-- pool_key is an arbitrary-length coordinate key (a JSON array of members), and making it part of a
-- primary key forces a length cap that the coordinate's own semantics do not have. seq is the dense,
-- per-run emission order the repository already assigns everywhere else.
CREATE TABLE IF NOT EXISTS allocation_pool (
  run_id        TEXT    NOT NULL REFERENCES allocation_run (run_id) ON DELETE CASCADE,
  seq           INTEGER NOT NULL,
  stage_id      TEXT    NOT NULL,
  pool_key      TEXT    NOT NULL,
  input_amount  INTEGER NOT NULL,
  output_amount INTEGER NOT NULL,
  target_count  INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (run_id, seq)
);

CREATE TABLE IF NOT EXISTS allocation_line (
  run_id           TEXT    NOT NULL REFERENCES allocation_run (run_id) ON DELETE CASCADE,
  seq              INTEGER NOT NULL,
  stage_id         TEXT    NOT NULL,
  rule_id          TEXT    NOT NULL,
  pool_key         TEXT    NOT NULL,
  target_key       TEXT    NOT NULL,
  target_row_id    TEXT    NOT NULL,
  pool_amount      INTEGER NOT NULL,
  share_amount     INTEGER NOT NULL,
  weight           INTEGER NOT NULL,
  denominator      INTEGER NOT NULL,
  allocated_amount INTEGER NOT NULL,
  settlement_order INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (run_id, seq)
);

CREATE INDEX IF NOT EXISTS idx_line_target ON allocation_line (run_id, target_key);
CREATE INDEX IF NOT EXISTS idx_line_target_row ON allocation_line (run_id, target_row_id, seq);
-- Reading one pool's ledger group is how a result page explains its ranks without reading the run.
CREATE INDEX IF NOT EXISTS idx_line_pool ON allocation_line (run_id, stage_id, rule_id, pool_key);

-- Terminal output rows; see the MySQL variant for why coordinate is one JSON key.
CREATE TABLE IF NOT EXISTS allocation_result (
  run_id     TEXT    NOT NULL REFERENCES allocation_run (run_id) ON DELETE CASCADE,
  seq        INTEGER NOT NULL,
  stage_id   TEXT    NOT NULL,
  row_id     TEXT    NOT NULL,
  coordinate TEXT    NOT NULL,
  amount     INTEGER NOT NULL,
  PRIMARY KEY (run_id, seq)
);

-- Every 1,024th row position maps to its actual sequence number for deep pages.
CREATE TABLE IF NOT EXISTS allocation_result_anchor (
  run_id     TEXT    NOT NULL REFERENCES allocation_run (run_id) ON DELETE CASCADE,
  row_offset INTEGER NOT NULL,
  seq        INTEGER NOT NULL,
  PRIMARY KEY (run_id, row_offset)
);

CREATE TABLE IF NOT EXISTS allocation_provenance (
  run_id         TEXT    NOT NULL REFERENCES allocation_run (run_id) ON DELETE CASCADE,
  seq            INTEGER NOT NULL,
  kind           TEXT    NOT NULL,
  stage_id       TEXT    NOT NULL,
  subject_key    TEXT    NOT NULL,
  subject_sha256 TEXT    NOT NULL,
  event_code     TEXT,
  parent_row_id  TEXT    NOT NULL,
  amount         INTEGER NOT NULL,
  PRIMARY KEY (run_id, seq)
);
CREATE INDEX IF NOT EXISTS idx_provenance_subject ON allocation_provenance (run_id, kind, subject_sha256, seq);
