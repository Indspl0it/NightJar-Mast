-- NightJar Mast store schema, version 2: the changes on top of version 1 (`schema-v1.sql`).
--
-- The full schema of version 2 is `schema-v1.sql` followed by this file. The Room entities make these
-- tables column for column and index for index, the exported Room schema JSON (`2.json`) must match
-- them, and the migration from version 1 (`StoreMigrations`) makes exactly these statements.

-- ===== travel =====
CREATE TABLE arrival_entries (                -- "Arrived" rows of the timeline; no position is stored
  id          INTEGER PRIMARY KEY,
  ts_ms       INTEGER NOT NULL,
  sim_id      INTEGER NOT NULL,               -- SIM slot, from 0; -1 for the device
  mcc         TEXT    NOT NULL,               -- mobile country code after the return
  place_name  TEXT,                           -- ISO region code or place name; NULL when not known
  reason      TEXT    NOT NULL,               -- new_country | far_away
  off_minutes INTEGER NOT NULL);              -- minutes without service
CREATE INDEX idx_arrival_ts ON arrival_entries(ts_ms);
