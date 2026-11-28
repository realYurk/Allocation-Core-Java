-- MySQL 8.0.17+ only. Run once on existing schemas before writing case-distinct identities.
-- The existing composite unique index is rebuilt with exact, non-padding string comparison.
ALTER TABLE allocation_run
    MODIFY COLUMN tenant_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL DEFAULT '',
    MODIFY COLUMN idempotency_key VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL;
