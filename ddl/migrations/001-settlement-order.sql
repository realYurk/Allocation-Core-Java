-- Apply once to an existing MySQL, PostgreSQL or SQLite schema before upgrading the engine.
-- Historical rows retain 0 (unknown rank) and their original settlement amounts.
ALTER TABLE allocation_line ADD COLUMN settlement_order INTEGER NOT NULL DEFAULT 0;
