-- NightJar Mast store schema, version 9: the changes on top of version 8 (`schema-v1.sql`, `schema-v2.sql`,
-- `schema-v3.sql`, `schema-v4.sql`, `schema-v5.sql`, `schema-v6.sql`, `schema-v7.sql`, `schema-v8.sql`).
--
-- The full schema of version 9 is `schema-v1.sql`, then `schema-v2.sql`, then `schema-v3.sql`, then
-- `schema-v4.sql`, then `schema-v5.sql`, then `schema-v6.sql`, then `schema-v7.sql`, then `schema-v8.sql`,
-- then this file. This file adds two tables for the list of known towers:
-- `cell_days`, one row for each cell and local calendar day on which the phone saw the cell, and
-- `tower_states`, the state of a tower that the app or the user set and that stays until the user removes
-- it. The Room entities make the tables and the index column for column, and the exported Room schema
-- JSON (`9.json`) must match it.
-- The migration from version 8 (`StoreMigrations`) creates both tables and fills `cell_days` from the stored
-- sightings. No row of another table changes.
-- ===== calendar days of cell sightings =====
CREATE TABLE cell_days (
  cell_key  TEXT    NOT NULL,                 -- canonical cell key of the cell the phone saw
  day       INTEGER NOT NULL,                 -- local calendar day, days since 1970-01-01
  ts_ms     INTEGER NOT NULL,                 -- time of the first sighting of the cell on that day
  PRIMARY KEY (cell_key, day));
CREATE INDEX idx_cell_days_ts ON cell_days(ts_ms);
-- ===== tower states that stay until the user removes them =====
CREATE TABLE tower_states (
  cell_key  TEXT    NOT NULL PRIMARY KEY,     -- canonical cell key of the tower
  state     TEXT    NOT NULL,                 -- 'untrusted' (the only state that the app stores)
  set_by    TEXT    NOT NULL,                 -- 'app' or 'user'
  area_key  TEXT,                             -- area where the state was set (`gps:<geohash>` or `tower:<plmn>:<tac>`), or NULL
  set_ms    INTEGER NOT NULL);                -- time the state was set, UTC epoch milliseconds
