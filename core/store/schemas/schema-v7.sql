-- NightJar Mast store schema, version 7: the changes on top of version 6 (`schema-v1.sql`, `schema-v2.sql`,
-- `schema-v3.sql`, `schema-v4.sql`, `schema-v5.sql`, `schema-v6.sql`).
--
-- The full schema of version 7 is `schema-v1.sql`, then `schema-v2.sql`, then `schema-v3.sql`, then
-- `schema-v4.sql`, then `schema-v5.sql`, then `schema-v6.sql`, then this file. This file adds the
-- `info_daily_counts` table: the daily count of the Info incidents that aged out. Retention keeps the full
-- detail of an Info incident for 7 days, adds the incident to one row of this table, and deletes the
-- incident. A row is deleted 1 year after its last time. The Room entities make the table and the index
-- column for column, and the exported Room schema JSON (`7.json`) must match it.
-- The migration from version 6 (`StoreMigrations`) creates the table and gives each incident of the removed
-- type `info` the real type of its findings. No row of another table changes.
-- ===== daily counts of Info incidents =====
CREATE TABLE info_daily_counts (
  day            TEXT    NOT NULL,            -- local calendar day, ISO form, set when the row was made
  kind           TEXT    NOT NULL,            -- incident type key
  sims           TEXT    NOT NULL,            -- SIM slots, ascending, joined by commas; empty = device-wide
  finding_count  INTEGER NOT NULL,            -- findings of the folded incidents, at least 1
  start_ms       INTEGER NOT NULL,            -- start of the first folded incident
  end_ms         INTEGER NOT NULL,            -- time of the last finding of the folded incidents
  PRIMARY KEY (day, kind, sims));
CREATE INDEX idx_info_daily_end ON info_daily_counts(end_ms);
