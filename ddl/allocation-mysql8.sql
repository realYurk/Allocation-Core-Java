-- Allocation Core — MySQL 8.0.17+ schema.
--
-- Money convention: every *_amount column is an integer count of 10^-precision units, where precision
-- comes from the rule (0..6). A value of 123456 at precision 2 means 1234.56. Storing scaled integers
-- rather than DECIMAL is deliberate: the engine's arithmetic is exact in that domain, and a DECIMAL
-- column invites a re-scaling step that could round money while moving it.
--
-- The run table is the audit spine. Everything else hangs off run_id and is immutable once the run is
-- PUBLISHED.


-- tenant_id is '' for a single-tenant deployment, so the same statements run everywhere and the
-- composite unique key degenerates into the key on idempotency_key that it always was. The child tables
-- carry no tenant column: run_id is a global primary key, so a child row can only be reached through a
-- run, and it is the run that is filtered.
CREATE TABLE IF NOT EXISTS allocation_run (
  run_id          VARCHAR(32)  NOT NULL,
  tenant_id       VARCHAR(64)  COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '',
  rule_code       VARCHAR(64)  NOT NULL,
  rule_sha256     CHAR(64)     NOT NULL,
  -- The rule this run executed, byte for byte. TEXT and not a JSON type on purpose: MySQL's JSON and
  -- PostgreSQL's jsonb both normalise what you put in (key order, whitespace, number formatting), and the
  -- digest recorded above is a digest of the exact bytes. A database that reformats the document would
  -- make every run fail its own integrity check.
  rule_json       LONGTEXT         NULL,
  idempotency_key VARCHAR(128) COLLATE utf8mb4_0900_bin NULL,
  request_sha256  CHAR(64)     NOT NULL,
  status          VARCHAR(16)  NOT NULL,
  -- The rule's precision (decimal places, 0..6). Named `scale`, not `precision`, on purpose: PRECISION
  -- is a reserved word in both MySQL and PostgreSQL, and the repository sends one SQL string to all three
  -- dialects. A reserved-word column name would force dialect-specific quoting into every statement.
  scale           TINYINT      NOT NULL,
  input_amount    BIGINT       NOT NULL DEFAULT 0,
  output_amount   BIGINT       NOT NULL DEFAULT 0,
  pool_count      INT          NOT NULL DEFAULT 0,
  row_count       BIGINT       NOT NULL DEFAULT 0,
  result_count    BIGINT       NULL,
  engine_version  VARCHAR(32)  NOT NULL,
  failure_code    VARCHAR(16)      NULL,
  failure_message VARCHAR(512)     NULL,
  started_at      BIGINT       NOT NULL,
  finished_at     BIGINT           NULL,
  create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (run_id),
  -- Scoped to the tenant: two companies both numbering their monthly batch "2026-01" is normal, and an
  -- index that made the second one fail would be a bug with a plausible-looking error message. MySQL
  -- treats NULLs as distinct in a unique index, so runs submitted without a key stay unfindable, as before.
  UNIQUE KEY uk_idem (tenant_id, idempotency_key),
  KEY idx_rule_time (rule_code, create_time),
  KEY idx_status (status, create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- A pool's balance proof, one row per pool per stage. The primary key is (run_id, seq) rather than
-- (run_id, stage_id, pool_key): pool_key is an arbitrary-length coordinate key (a JSON array of members,
-- up to 30 dimensions), so it cannot be a primary-key column in MySQL — a full VARCHAR(1024) under
-- utf8mb4 is 4096 bytes, well past InnoDB's 3072-byte key limit, and primary keys take no prefix. Giving
-- the table the same (run_id, seq) spine as allocation_line and allocation_result removes a length cap
-- the coordinate's semantics never had.
CREATE TABLE IF NOT EXISTS allocation_pool (
  run_id        VARCHAR(32) NOT NULL,
  seq           BIGINT      NOT NULL,
  stage_id      VARCHAR(64) NOT NULL,
  pool_key      LONGTEXT    NOT NULL,
  input_amount  BIGINT      NOT NULL,
  output_amount BIGINT      NOT NULL,
  target_count  INT         NOT NULL DEFAULT 0,
  PRIMARY KEY (run_id, seq),
  CONSTRAINT fk_pool_run FOREIGN KEY (run_id) REFERENCES allocation_run (run_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS allocation_line (
  run_id           VARCHAR(32)  NOT NULL,
  seq              BIGINT       NOT NULL,
  stage_id         VARCHAR(64)  NOT NULL,
  rule_id          VARCHAR(64)  NOT NULL,
  -- Coordinate keys have no length cap (a rule declares up to 30 dimensions of arbitrary business
  -- strings), so these are LONGTEXT, not VARCHAR. The prefix lengths on idx_line_target / idx_line_pool
  -- exist only to satisfy InnoDB's 3072-byte index limit; reading a full key reads the row, not the index.
  pool_key         LONGTEXT     NOT NULL,
  target_key       LONGTEXT     NOT NULL,
  target_row_id    VARCHAR(128)  NOT NULL,
  pool_amount      BIGINT       NOT NULL,
  share_amount     BIGINT       NOT NULL,
  weight           BIGINT       NOT NULL,
  denominator      BIGINT       NOT NULL,
  allocated_amount BIGINT       NOT NULL,
  settlement_order INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (run_id, seq),
  KEY idx_line_target (run_id, target_key(255)),
  KEY idx_line_target_row (run_id, target_row_id, seq),
  -- Reading one pool's ledger group is how a result page explains its ranks without reading the run.
  KEY idx_line_pool (run_id, stage_id, rule_id, pool_key(191)),
  CONSTRAINT fk_line_run FOREIGN KEY (run_id) REFERENCES allocation_run (run_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Terminal output rows. `coordinate` is the canonical JSON array of members, not one column per
-- dimension: a rule declares between 1 and 30 dimensions, so a fixed column set cannot exist. Keeping
-- the engine's own key means a stored coordinate compares byte for byte with a computed one.
-- `seq` preserves emission order, which is what pagination has to page over; without it a page boundary
-- falls wherever the optimiser feels like putting it.
CREATE TABLE IF NOT EXISTS allocation_result (
  run_id     VARCHAR(32)   NOT NULL,
  seq        BIGINT        NOT NULL,
  stage_id   VARCHAR(64)   NOT NULL,
  row_id     VARCHAR(128)  NOT NULL,
  coordinate LONGTEXT      NOT NULL,
  amount     BIGINT        NOT NULL,
  PRIMARY KEY (run_id, seq),
  CONSTRAINT fk_result_run FOREIGN KEY (run_id) REFERENCES allocation_run (run_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Every 1,024th row position maps to its actual sequence number for deep pages.
CREATE TABLE IF NOT EXISTS allocation_result_anchor (
  run_id     VARCHAR(32) NOT NULL,
  row_offset BIGINT      NOT NULL,
  seq        BIGINT      NOT NULL,
  PRIMARY KEY (run_id, row_offset),
  CONSTRAINT fk_result_anchor_run FOREIGN KEY (run_id) REFERENCES allocation_run (run_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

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
